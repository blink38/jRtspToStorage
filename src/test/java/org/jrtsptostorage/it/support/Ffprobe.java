package org.jrtsptostorage.it.support;

import com.jayway.jsonpath.JsonPath;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Reads a media file with the local ffprobe. */
public final class Ffprobe {

    private Ffprobe() {
    }

    /** One stream: type (video/audio), codec, start time and the Matroska DURATION tag (seconds, if present). */
    public record Stream(String type, String codec, double startTime, Optional<Double> duration) {
    }

    /** Container duration (seconds) and streams. */
    public record Probe(double duration, List<Stream> streams) {

        public Optional<Stream> video() {
            return streams.stream().filter(s -> "video".equals(s.type())).findFirst();
        }

        public Optional<Stream> audio() {
            return streams.stream().filter(s -> "audio".equals(s.type())).findFirst();
        }
    }

    /** Probes {@code file}; fails if ffprobe reports an error. */
    public static Probe probe(Path file) {
        Tools.Result r = Tools.run(List.of(Tools.ffprobe().toString(), "-v", "error",
                "-show_entries", "format=duration:stream=codec_type,codec_name,start_time:stream_tags=DURATION",
                "-of", "json", file.toString()), 60);
        if (r.exitCode() != 0) {
            throw new AssertionError("ffprobe failed on " + file + ": " + r.output());
        }
        String json = r.output().substring(r.output().indexOf('{'));
        Object doc = JsonPath.parse(json).json();
        double duration = Double.parseDouble(JsonPath.read(doc, "$.format.duration").toString());
        List<Map<String, Object>> raw = JsonPath.read(doc, "$.streams");
        List<Stream> streams = new ArrayList<>();
        for (Map<String, Object> s : raw) {
            Object tags = s.get("tags");
            Optional<Double> d = Optional.empty();
            if (tags instanceof Map<?, ?> m) {
                Object v = m.get("DURATION");
                if (v != null) {
                    d = Optional.of(parseHms(v.toString()));
                }
            }
            Object start = s.get("start_time");
            streams.add(new Stream(String.valueOf(s.get("codec_type")), String.valueOf(s.get("codec_name")),
                    start == null ? 0 : Double.parseDouble(start.toString()), d));
        }
        return new Probe(duration, streams);
    }

    /** {@code 00:00:10.033000000} → 10.033. */
    static double parseHms(String hms) {
        String[] p = hms.split(":");
        return Integer.parseInt(p[0]) * 3600.0 + Integer.parseInt(p[1]) * 60.0 + Double.parseDouble(p[2]);
    }
}

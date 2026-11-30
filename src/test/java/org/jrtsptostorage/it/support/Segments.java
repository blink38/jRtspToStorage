package org.jrtsptostorage.it.support;

import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** Remote segment keys {@code <camera>/yyyy/MM/dd/<camera>_yyyyMMdd_HHmmss.mkv}. */
public final class Segments {

    public static final String LIVE_SUFFIX = ".live";

    private Segments() {
    }

    /** Final segment keys of {@code camera} among {@code keys} (no {@code .live}/{@code .part}), sorted. */
    public static List<String> finalKeys(List<String> keys, String camera) {
        return keys.stream()
                .filter(k -> k.startsWith(camera + "/") && k.endsWith(".mkv"))
                .sorted()
                .toList();
    }

    /** {@code .live} keys of {@code camera} (suffix kept), sorted. */
    public static List<String> liveKeys(List<String> keys, String camera) {
        return keys.stream()
                .filter(k -> k.startsWith(camera + "/") && k.endsWith(".mkv" + LIVE_SUFFIX))
                .sorted()
                .toList();
    }

    /** Asserts the layout of spec decision 6 and that the date directories match the file name. */
    public static void assertLayout(String key, String camera) {
        Pattern p = Pattern.compile("^" + Pattern.quote(camera)
                + "/(\\d{4})/(\\d{2})/(\\d{2})/" + Pattern.quote(camera) + "_(\\d{8})_\\d{6}\\.mkv$");
        var m = p.matcher(key);
        assertThat(m.matches()).as("remote key layout of %s", key).isTrue();
        assertThat(m.group(1) + m.group(2) + m.group(3)).as("date directories of %s", key).isEqualTo(m.group(4));
    }

    /**
     * Asserts that {@code file} is readable by ffprobe with the variant's codecs and sane A/V timestamps: every
     * stream starts near 0 and lasts about as long as the file (wall-clock timestamps; without them the C6N tracks
     * would be hours apart). A full segment lasts about the configured 10 s.
     */
    public static Ffprobe.Probe assertPlayable(java.nio.file.Path file, FakeCamera.Variant variant,
            boolean fullSegment) {
        Ffprobe.Probe probe = Ffprobe.probe(file);
        String what = file.getFileName().toString();
        assertThat(probe.video()).as("video stream of %s", what).isPresent();
        assertThat(probe.video().get().codec()).as("video codec of %s", what).isEqualTo(variant.videoCodec);
        if (variant.audioCodec == null) {
            assertThat(probe.audio()).as("audio stream of %s", what).isEmpty();
        } else {
            assertThat(probe.audio()).as("audio stream of %s", what).isPresent();
            assertThat(probe.audio().get().codec()).as("audio codec of %s", what).isEqualTo(variant.audioCodec);
        }
        assertThat(probe.duration()).as("duration of %s", what).isGreaterThan(0.5);
        if (fullSegment) {
            assertThat(probe.duration()).as("duration of full segment %s", what).isBetween(8.0, 12.5);
        }
        for (Ffprobe.Stream s : probe.streams()) {
            assertThat(s.startTime()).as("%s start time of %s", s.type(), what).isBetween(-0.5, 1.5);
            s.duration().ifPresent(d -> assertThat(d)
                    .as("%s track duration of %s vs file duration %s", s.type(), what, probe.duration())
                    .isCloseTo(probe.duration(), org.assertj.core.data.Offset.offset(1.5)));
        }
        return probe;
    }

    public static String fileName(String key) {
        return key.substring(key.lastIndexOf('/') + 1);
    }
}

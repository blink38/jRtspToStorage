package org.jrtsptostorage.recording;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.jrtsptostorage.config.RecordingProperties;
import org.jrtsptostorage.util.RtspUrls;
import org.jrtsptostorage.util.SegmentName;
import org.springframework.stereotype.Component;

/**
 * Builds the ffmpeg argument list of spec §6 (without the executable). The result contains the camera password:
 * pass it to ffmpeg only, log it through {@link RtspUrls#mask} only.
 */
@Component
public class FfmpegCommandBuilder {

    private final RecordingProperties recording;

    public FfmpegCommandBuilder(RecordingProperties recording) {
        this.recording = recording;
    }

    /** Arguments of spec §6, exactly. */
    public List<String> build(RecordingRequest request) {
        return build(request, null);
    }

    /**
     * Arguments of spec §6; when {@code progressUrl} is not null, {@code -progress <url>} (global option used by
     * Jaffree's progress listener) is inserted right after {@code -loglevel warning}. Never adds {@code -nostdin}:
     * a graceful stop sends {@code q} on stdin.
     */
    public List<String> build(RecordingRequest request, String progressUrl) {
        List<String> args = new ArrayList<>(List.of("-hide_banner", "-loglevel", "warning"));
        if (progressUrl != null) {
            args.add("-progress");
            args.add(progressUrl);
        }
        args.addAll(List.of(
                "-rtsp_transport", recording.rtspTransport(),
                "-timeout", Long.toString(recording.socketTimeout().toNanos() / 1_000)));
        if (recording.wallclockTimestamps()) {
            // The C6N sends no RTCP sender reports over TCP: audio and video RTP clocks are unrelated and would be
            // hours apart in the MKV. Timestamping packets on reception keeps them in sync (no B-frames, so safe).
            args.addAll(List.of("-use_wallclock_as_timestamps", "1"));
        }
        args.addAll(List.of(
                "-i", RtspUrls.withCredentials(request.rtspUrl(), request.user(), request.password()),
                "-map", "0:v:0",
                "-map", "0:a?",
                "-c", "copy",
                "-f", "segment",
                "-segment_time", seconds(request.segmentDuration()),
                "-segment_atclocktime", "1",
                "-segment_format", "matroska",
                "-reset_timestamps", "1",
                "-strftime", "1",
                outputPattern(request)));
        return args;
    }

    /** {@code <outputDir>/<camera>_%Y%m%d_%H%M%S.mkv}. */
    public static String outputPattern(RecordingRequest request) {
        return request.outputDirectory().resolve(request.camera()) + SegmentName.FFMPEG_PATTERN_SUFFIX;
    }

    /** Whole seconds when possible ({@code 60}), otherwise decimal seconds ({@code 12.5}). */
    static String seconds(Duration d) {
        return BigDecimal.valueOf(d.toMillis(), 3).stripTrailingZeros().toPlainString();
    }
}

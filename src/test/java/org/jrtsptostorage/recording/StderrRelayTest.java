package org.jrtsptostorage.recording;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.kokorin.jaffree.JaffreeException;
import com.github.kokorin.jaffree.process.JaffreeAbnormalExitException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

/** StderrRelay (masking of ffmpeg output), JaffreeStreamRecorder.translate and FfmpegExitException. */
class StderrRelayTest {

    private static final String PASSWORD = "p@ss w:rd";
    private static final String ENCODED = "p%40ss%20w%3Ard";

    @Test
    void masksUrlsRawAndEncodedPasswordInEveryLine() {
        StderrRelay relay = new StderrRelay("salon", PASSWORD);
        relay.accept("[rtsp @ 0x1] rtsp://admin:" + ENCODED + "@192.168.0.94:554/h264: 401 Unauthorized");
        relay.accept("password echoed raw: " + PASSWORD);
        relay.accept("password echoed encoded: " + ENCODED + " end");
        assertThat(relay.recentLines()).containsExactly(
                "[rtsp @ 0x1] rtsp://admin:***@192.168.0.94:554/h264: 401 Unauthorized",
                "password echoed raw: ***",
                "password echoed encoded: *** end");
        assertThat(String.join("\n", relay.recentLines())).doesNotContain("p@ss", ENCODED);
    }

    @Test
    void maskReplacesSecretsInArbitraryText() {
        StderrRelay relay = new StderrRelay("salon", PASSWORD);
        assertThat(relay.mask("x " + PASSWORD + " y " + ENCODED)).isEqualTo("x *** y ***");
    }

    @Test
    void shortOrMissingPasswordsAreNotReplacedLiterally() {
        StderrRelay relay = new StderrRelay("salon", "ab");
        assertThat(relay.mask("about rtsp://u:ab@h/x")).isEqualTo("about rtsp://u:***@h/x");
        assertThat(new StderrRelay("salon", null).mask("rtsp://u:pw@h")).isEqualTo("rtsp://u:***@h");
    }

    @Test
    void timestampNoiseIsNotKeptAsLastError() {
        StderrRelay relay = new StderrRelay("salon", "secret");
        relay.accept("real error: Connection refused");
        relay.accept("[segment @ 0x55] Non-monotonic DTS in output stream 0:0; previous: 201, current: 201; changing to 202.");
        relay.accept("[segment @ 0x55] Timestamps are unset in a packet for stream 0. This is deprecated");
        relay.accept("[matroska @ 0x56] Starting new cluster due to timestamp");
        relay.accept("    Last message repeated 58 times");
        relay.accept("[null @ 0x57] Application provided invalid, non monotonically increasing dts to muxer");
        assertThat(relay.recentLines()).containsExactly("real error: Connection refused");
        assertThat(relay.lastLine()).contains("real error: Connection refused");
    }

    @Test
    void ignoresBlankAndStatisticsLinesAndKeepsLastFive() {
        StderrRelay relay = new StderrRelay("salon", "secret");
        relay.accept("   ");
        relay.accept("frame=  120 fps= 15 q=-1.0 size=  1024kB time=00:00:08.00");
        relay.accept("size=    2048kB time=00:00:16.00 bitrate=1000kbits/s");
        assertThat(relay.recentLines()).isEmpty();
        assertThat(relay.lastLine()).isEmpty();
        for (int i = 1; i <= 7; i++) {
            relay.accept("  line " + i + "  ");
        }
        assertThat(relay.recentLines()).containsExactly("line 3", "line 4", "line 5", "line 6", "line 7");
        assertThat(relay.lastLine()).contains("line 7");
        assertThat(relay.getErrorLogMessages()).isEmpty();
    }

    @Test
    void readConsumesTheWholeStreamAndReturnsAResult() {
        StderrRelay relay = new StderrRelay("salon", "secret");
        InputStream in = new ByteArrayInputStream(
                "Opening input\nrtsp://admin:secret@h/x: Connection refused\n".getBytes(StandardCharsets.UTF_8));
        assertThat(relay.read(in)).isNotNull();
        assertThat(relay.recentLines()).containsExactly("Opening input", "rtsp://admin:***@h/x: Connection refused");
    }

    @Test
    void readSurvivesStreamErrors() {
        StderrRelay relay = new StderrRelay("salon", "secret");
        InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("Stream closed");
            }
        };
        assertThat(relay.read(broken)).isNotNull();
    }

    // ------------------------------------------------------------------ JaffreeStreamRecorder.translate

    @Test
    void translateAbnormalExitUsesLastMaskedLine() {
        StderrRelay relay = new StderrRelay("salon", "secret");
        relay.accept("rtsp://admin:secret@h/x: Invalid data found when processing input");
        FfmpegExitException e = JaffreeStreamRecorder.translate(
                new CompletionException(new JaffreeAbnormalExitException("Process execution has ended with non-zero "
                        + "status: 1. rtsp://admin:secret@h/x", List.of())),
                new ProcessStopper(), relay);
        assertThat(e).hasMessage("ffmpeg exited with status -1: rtsp://admin:***@h/x: Invalid data found when "
                + "processing input");
        assertThat(e.exitCode()).isEqualTo(-1);
        assertThat(e.recentOutput()).containsExactly("rtsp://admin:***@h/x: Invalid data found when processing input");
        assertThat(e.getCause()).isNull();
        assertThat(e.isNoSpaceLeft()).isFalse();
    }

    @Test
    void translateOtherFailureMasksMessageAndRootCause() {
        StderrRelay relay = new StderrRelay("salon", "secret");
        Exception error = new JaffreeException("Failed to start rtsp://admin:secret@h",
                new IOException("No space left on device secret"));
        FfmpegExitException e = JaffreeStreamRecorder.translate(error, new ProcessStopper(), relay);
        assertThat(e.getMessage())
                .startsWith("ffmpeg failed: Failed to start rtsp://admin:***@h (IOException: No space left on device")
                .doesNotContain("secret");
        assertThat(e.isNoSpaceLeft()).isTrue();
    }

    @Test
    void translateWithoutCauseAndWithLastLine() {
        StderrRelay relay = new StderrRelay("salon", "secret");
        relay.accept("last words");
        FfmpegExitException e = JaffreeStreamRecorder.translate(new IllegalStateException("boom"),
                new ProcessStopper(), relay);
        assertThat(e).hasMessage("ffmpeg failed: boom — last output: last words");
    }

    @Test
    void noSpaceLeftDetectedInRecentOutput() {
        FfmpegExitException e = new FfmpegExitException("ffmpeg exited with status 1", 1,
                List.of("[segment @ 0x1] Failed to open segment: No space left on device"));
        assertThat(e.isNoSpaceLeft()).isTrue();
        assertThat(e.exitCode()).isEqualTo(1);
        assertThat(FfmpegExitException.isNoSpaceLeft(null)).isFalse();
    }
}

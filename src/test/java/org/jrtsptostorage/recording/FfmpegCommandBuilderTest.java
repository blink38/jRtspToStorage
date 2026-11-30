package org.jrtsptostorage.recording;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.jrtsptostorage.config.RecordingProperties;
import org.jrtsptostorage.config.RecordingProperties.BackoffDefaults;
import org.jrtsptostorage.testsupport.TestProps;
import org.junit.jupiter.api.Test;

class FfmpegCommandBuilderTest {

    private static final BackoffDefaults BACKOFF = new BackoffDefaults(Duration.ofSeconds(2), Duration.ofMinutes(5), 2.0);

    private static RecordingRequest request(String user, String password, Duration segment) {
        return new RecordingRequest("salon", TestProps.CAMERA_URL, user, password,
                Path.of("/var/lib/jrtsp/buffer/salon"), segment);
    }

    @Test
    void buildsExactSpecCommand() {
        FfmpegCommandBuilder builder = new FfmpegCommandBuilder(TestProps.recording());
        List<String> args = builder.build(request("admin", "secret", Duration.ofMinutes(1)));
        assertThat(args).containsExactly(
                "-hide_banner", "-loglevel", "warning",
                "-rtsp_transport", "tcp", "-timeout", "10000000", "-use_wallclock_as_timestamps", "1",
                "-i", "rtsp://admin:secret@192.168.0.94:554/h264/ch1/main/av_stream",
                "-map", "0:v:0", "-map", "0:a?", "-c", "copy",
                "-f", "segment", "-segment_time", "60", "-segment_atclocktime", "1",
                "-segment_format", "matroska", "-reset_timestamps", "1", "-strftime", "1",
                "/var/lib/jrtsp/buffer/salon/salon_%Y%m%d_%H%M%S.mkv");
    }

    @Test
    void omitsWallclockOptionWhenDisabled() {
        RecordingProperties rec = TestProps.recording(Duration.ofMinutes(1), Duration.ofSeconds(30), false, BACKOFF);
        List<String> args = new FfmpegCommandBuilder(rec).build(request("admin", "secret", Duration.ofMinutes(1)));
        assertThat(args).doesNotContain("-use_wallclock_as_timestamps");
        assertThat(args.subList(3, 8)).containsExactly("-rtsp_transport", "tcp", "-timeout", "10000000", "-i");
    }

    @Test
    void insertsProgressRightAfterLogLevel() {
        List<String> args = new FfmpegCommandBuilder(TestProps.recording())
                .build(request("admin", "secret", Duration.ofMinutes(1)), "tcp://127.0.0.1:4242");
        assertThat(args.subList(0, 6)).containsExactly("-hide_banner", "-loglevel", "warning", "-progress",
                "tcp://127.0.0.1:4242", "-rtsp_transport");
        assertThat(args).hasSize(32);
    }

    @Test
    void neverAddsNostdin() {
        FfmpegCommandBuilder builder = new FfmpegCommandBuilder(TestProps.recording());
        assertThat(builder.build(request("admin", "secret", Duration.ofMinutes(1)))).doesNotContain("-nostdin");
        assertThat(builder.build(request("admin", "secret", Duration.ofMinutes(1)), "tcp://x"))
                .doesNotContain("-nostdin");
    }

    @Test
    void socketTimeoutInMicroseconds() {
        RecordingProperties rec = new RecordingProperties(Path.of("ffmpeg"), Duration.ofMinutes(1), "udp",
                Duration.ofMillis(2500), Duration.ofSeconds(30), true, BACKOFF);
        List<String> args = new FfmpegCommandBuilder(rec).build(request(null, null, Duration.ofMinutes(1)));
        assertThat(args).containsSequence("-rtsp_transport", "udp", "-timeout", "2500000");
    }

    @Test
    void segmentDurationInSeconds() {
        FfmpegCommandBuilder builder = new FfmpegCommandBuilder(TestProps.recording());
        assertThat(builder.build(request("a", "b", Duration.ofSeconds(10)))).containsSequence("-segment_time", "10");
        assertThat(builder.build(request("a", "b", Duration.ofHours(1)))).containsSequence("-segment_time", "3600");
        assertThat(FfmpegCommandBuilder.seconds(Duration.ofMillis(12_500))).isEqualTo("12.5");
        assertThat(FfmpegCommandBuilder.seconds(Duration.ofSeconds(60))).isEqualTo("60");
        assertThat(FfmpegCommandBuilder.seconds(Duration.ofMillis(10_250))).isEqualTo("10.25");
    }

    @Test
    void encodesCredentialsWithSpecialCharacters() {
        List<String> args = new FfmpegCommandBuilder(TestProps.recording())
                .build(request("ad:min", "p@ss:w/o%rd 1", Duration.ofMinutes(1)));
        assertThat(args).containsSequence("-i",
                "rtsp://ad%3Amin:p%40ss%3Aw%2Fo%25rd%201@192.168.0.94:554/h264/ch1/main/av_stream");
    }

    @Test
    void noCredentialsWhenUserMissing() {
        List<String> args = new FfmpegCommandBuilder(TestProps.recording())
                .build(request(null, null, Duration.ofMinutes(1)));
        assertThat(args).containsSequence("-i", TestProps.CAMERA_URL);
    }

    @Test
    void outputPatternUsesCameraPrefix() {
        RecordingRequest r = new RecordingRequest("entree", TestProps.CAMERA_URL, null, null,
                Path.of("/spool/entree"), Duration.ofMinutes(1));
        assertThat(FfmpegCommandBuilder.outputPattern(r)).isEqualTo("/spool/entree/entree_%Y%m%d_%H%M%S.mkv");
    }

    @Test
    void requestToStringHidesPassword() {
        assertThat(request("admin", "topsecret", Duration.ofMinutes(1)).toString())
                .doesNotContain("topsecret")
                .contains("salon");
    }
}

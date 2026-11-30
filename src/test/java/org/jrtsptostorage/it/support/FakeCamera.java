package org.jrtsptostorage.it.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import static org.awaitility.Awaitility.await;

/**
 * Fake RTSP camera: one shared {@code bluenviron/mediamtx} container (RTSP over TCP, credentials required) and local
 * ffmpeg publishers pushing a test pattern ({@code testsrc} + {@code sine}) to one path each.
 */
public final class FakeCamera {

    public static final String IMAGE = "bluenviron/mediamtx:1.9.3";
    /** Read credentials of the daemon (see {@code it/mediamtx.yml}); special characters exercise URL encoding. */
    public static final String USER = "admin";
    public static final String PASSWORD = "Cam@Pass#42!";
    /** {@link #PASSWORD} as it appears URL-encoded in the ffmpeg command line. */
    public static final String PASSWORD_URL_ENCODED = "Cam%40Pass%2342%21";
    private static final String PUBLISH_USERINFO = "publisher:publisher-secret@";
    private static final int RTSP_PORT = 8554;

    private static GenericContainer<?> server;

    private FakeCamera() {
    }

    /** Video/audio variants. The HEVC ones reproduce the real EZVIZ C6N (HEVC, optional AAC 16 kHz mono). */
    public enum Variant {
        H264_AAC("h264", "aac"),
        H264_ALAW("h264", "pcm_alaw"),
        H264_NO_AUDIO("h264", null),
        HEVC_AAC("hevc", "aac"),
        HEVC_NO_AUDIO("hevc", null);

        public final String videoCodec;
        /** ffprobe codec name of the audio track, null without audio. */
        public final String audioCodec;

        Variant(String videoCodec, String audioCodec) {
            this.videoCodec = videoCodec;
            this.audioCodec = audioCodec;
        }

        public boolean isAvailable() {
            return !"hevc".equals(videoCodec) || Tools.hasLibx265();
        }

        /** Camera name derived from the variant, e.g. {@code hevc-aac}. */
        public String cameraName() {
            return name().toLowerCase().replace("_no_audio", "-noaudio").replace('_', '-');
        }

        /**
         * Small picture but a C6N-like bitrate (~1.2 Mbit/s, forced by noise): ffmpeg's segment muxer writes the
         * Matroska output in 256 KiB blocks, so a too light stream would leave the segment file empty for whole
         * segments (no growth for the stall watchdog, nothing to stream live).
         */
        List<String> encoderArgs() {
            List<String> args = new ArrayList<>(List.of("-vf", "noise=alls=40:allf=t"));
            if ("hevc".equals(videoCodec)) {
                args.addAll(List.of("-c:v", "libx265", "-preset", "ultrafast", "-b:v", "1200k", "-x265-params",
                        "log-level=error:keyint=15:min-keyint=15:bframes=0:vbv-maxrate=1200:vbv-bufsize=600"));
            } else {
                args.addAll(List.of("-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
                        "-g", "15", "-bf", "0", "-b:v", "1200k", "-maxrate", "1200k", "-bufsize", "600k"));
            }
            args.addAll(List.of("-pix_fmt", "yuv420p"));
            if ("aac".equals(audioCodec)) {
                args.addAll(List.of("-c:a", "aac", "-ar", "16000", "-ac", "1", "-b:a", "32k"));
            } else if ("pcm_alaw".equals(audioCodec)) {
                args.addAll(List.of("-c:a", "pcm_alaw", "-ar", "8000", "-ac", "1"));
            } else {
                args.add("-an");
            }
            return args;
        }
    }

    /** Starts (once) and returns the shared mediamtx container. */
    public static synchronized GenericContainer<?> server() {
        if (server == null) {
            GenericContainer<?> c = new GenericContainer<>(DockerImageName.parse(IMAGE))
                    .withCopyFileToContainer(MountableFile.forClasspathResource("it/mediamtx.yml"), "/mediamtx.yml")
                    .withExposedPorts(RTSP_PORT)
                    .waitingFor(Wait.forLogMessage(".*listener opened on :8554.*", 1)
                            .withStartupTimeout(Duration.ofSeconds(60)));
            c.start();
            server = c;
        }
        return server;
    }

    /** Camera URL as configured in the daemon (no credentials). */
    public static String url(String path) {
        GenericContainer<?> s = server();
        return "rtsp://" + s.getHost() + ":" + s.getMappedPort(RTSP_PORT) + "/" + path;
    }

    private static String urlWithUserInfo(String path, String userInfo) {
        return url(path).replace("rtsp://", "rtsp://" + userInfo);
    }

    /** Creates a publisher (not started) for {@code path}. */
    public static Publisher publisher(String path, Variant variant, Path logDir) {
        return new Publisher(path, variant, logDir);
    }

    /** A local ffmpeg process publishing a test pattern; can be stopped and restarted (camera outage). */
    public static final class Publisher implements AutoCloseable {

        private final String path;
        private final Variant variant;
        private final Path log;
        private volatile Process process;

        private Publisher(String path, Variant variant, Path logDir) {
            this.path = path;
            this.variant = variant;
            try {
                Files.createDirectories(logDir);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            this.log = logDir.resolve("publisher-" + path + ".log");
            Runtime.getRuntime().addShutdownHook(new Thread(this::stop));
        }

        public String path() {
            return path;
        }

        public Variant variant() {
            return variant;
        }

        /** Starts ffmpeg and waits until the stream can be read from mediamtx. */
        public synchronized Publisher start() {
            if (process != null && process.isAlive()) {
                return this;
            }
            List<String> cmd = new ArrayList<>(List.of(Tools.ffmpeg().toString(), "-hide_banner", "-nostdin",
                    "-loglevel", "warning", "-re",
                    "-f", "lavfi", "-i", "testsrc=size=320x240:rate=15"));
            if (variant.audioCodec != null) {
                int rate = "pcm_alaw".equals(variant.audioCodec) ? 8000 : 16000;
                cmd.addAll(List.of("-re", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=" + rate));
            }
            cmd.addAll(variant.encoderArgs());
            cmd.addAll(List.of("-f", "rtsp", "-rtsp_transport", "tcp", urlWithUserInfo(path, PUBLISH_USERINFO)));
            try {
                process = new ProcessBuilder(cmd)
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()))
                        .start();
            } catch (IOException e) {
                throw new IllegalStateException("Cannot start publisher " + path, e);
            }
            await("stream " + path + " readable").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500))
                    .until(this::readable);
            return this;
        }

        /** Kills the publisher: mediamtx drops the path and its readers (camera outage). */
        public synchronized void stop() {
            Process p = process;
            if (p == null) {
                return;
            }
            p.destroy();
            try {
                if (!p.waitFor(5, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    p.waitFor(5, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            process = null;
        }

        @Override
        public void close() {
            stop();
        }

        private boolean readable() {
            Process p = process;
            if (p == null || !p.isAlive()) {
                throw new IllegalStateException("Publisher " + path + " died, see " + log);
            }
            Tools.Result r = Tools.run(List.of(Tools.ffprobe().toString(), "-v", "error", "-rtsp_transport", "tcp",
                    "-timeout", "5000000", "-show_entries", "stream=codec_name", "-of", "csv=p=0",
                    urlWithUserInfo(path, USER + ":" + PASSWORD_URL_ENCODED + "@")), 20);
            return r.exitCode() == 0 && Arrays.stream(r.output().split("\n"))
                    .anyMatch(l -> l.strip().equals(variant.videoCodec));
        }
    }
}

package org.jrtsptostorage.it.support;

import com.icegreen.greenmail.junit5.GreenMailExtension;
import java.nio.file.Path;
import java.util.List;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * Daemon configuration for the integration tests: 10 s segments and short intervals, buffer/spool in per-class
 * directories, SMTP to GreenMail. Tests override individual values after {@link #common}.
 */
public final class DaemonProperties {

    public static final String MAIL_TO = "owner@example.test";
    public static final String MAIL_FROM = "jrtsp@example.test";

    private DaemonProperties() {
    }

    public static void common(DynamicPropertyRegistry r, LocalDirs dirs, GreenMailExtension mail) {
        r.add("recording.ffmpeg-path", () -> Tools.ffmpeg().toString());
        r.add("recording.segment-duration", () -> "10s");
        r.add("recording.socket-timeout", () -> "5s");
        r.add("recording.stall-timeout", () -> "15s");
        r.add("recording.restart-backoff.initial", () -> "1s");
        r.add("recording.restart-backoff.max", () -> "2s");

        r.add("buffer.directory", () -> dirs.buffer().toString());
        r.add("spool.directory", () -> dirs.spool().toString());
        r.add("spool.scan-interval", () -> "1s");

        r.add("upload.retry-backoff.initial", () -> "1s");
        r.add("upload.retry-backoff.max", () -> "2s");
        r.add("upload.live.flush-interval", () -> "1s");

        r.add("recovery.live-segments.min-age", () -> "1m");

        r.add("alerting.enabled", () -> "true");
        r.add("alerting.from", () -> MAIL_FROM);
        r.add("alerting.to[0]", () -> MAIL_TO);
        r.add("alerting.camera-offline-after", () -> "4s");
        r.add("alerting.storage-unreachable-after", () -> "3s");
        r.add("alerting.repeat-interval", () -> "1m");

        r.add("spring.mail.host", () -> "localhost");
        r.add("spring.mail.port", () -> mail.getSmtp().getPort());
        r.add("spring.mail.username", () -> "");
        r.add("spring.mail.password", () -> "");
        r.add("spring.mail.properties.mail.smtp.auth", () -> "false");
        r.add("spring.mail.properties.mail.smtp.starttls.enable", () -> "false");
    }

    /** A camera reading {@code path} on the fake camera server with the test credentials. */
    public static void camera(DynamicPropertyRegistry r, String name, String path, List<String> storages) {
        String p = "camera.flux." + name;
        r.add(p + ".flux.url", () -> FakeCamera.url(path));
        r.add(p + ".flux.user", () -> FakeCamera.USER);
        r.add(p + ".flux.password", () -> FakeCamera.PASSWORD);
        for (int i = 0; i < storages.size(); i++) {
            String storage = storages.get(i);
            r.add(p + ".storages[" + i + "]", () -> storage);
        }
    }

    public static void sftp(DynamicPropertyRegistry r, String name, SftpServer server, Path knownHosts) {
        String p = "storages." + name;
        r.add(p + ".type", () -> "ssh");
        r.add(p + ".host", server::host);
        r.add(p + ".port", server::port);
        r.add(p + ".user", () -> SftpServer.USER);
        r.add(p + ".private-key", () -> server.privateKey().toString());
        r.add(p + ".known-hosts", knownHosts::toString);
        r.add(p + ".base-path", () -> SftpServer.BASE_PATH);
    }

    public static void minio(DynamicPropertyRegistry r, String name, MinioServer server, String bucket) {
        String p = "storages." + name;
        r.add(p + ".type", () -> "minio");
        r.add(p + ".endpoint", server::endpoint);
        r.add(p + ".bucket", () -> bucket);
        r.add(p + ".access-key", server::accessKey);
        r.add(p + ".secret-key", server::secretKey);
        r.add(p + ".create-bucket", () -> "true");
    }

    public static void local(DynamicPropertyRegistry r, String name, Path basePath) {
        String p = "storages." + name;
        r.add(p + ".type", () -> "local");
        r.add(p + ".base-path", basePath::toString);
    }
}

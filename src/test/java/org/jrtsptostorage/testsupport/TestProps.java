package org.jrtsptostorage.testsupport;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jrtsptostorage.config.AlertingProperties;
import org.jrtsptostorage.config.BufferProperties;
import org.jrtsptostorage.config.CameraProperties;
import org.jrtsptostorage.config.CameraProperties.CameraConfig;
import org.jrtsptostorage.config.CameraProperties.Flux;
import org.jrtsptostorage.config.RecordingProperties;
import org.jrtsptostorage.config.RecordingProperties.BackoffDefaults;
import org.jrtsptostorage.config.SpoolProperties;
import org.jrtsptostorage.config.StorageProperties.StorageConfig;
import org.jrtsptostorage.config.StorageType;
import org.jrtsptostorage.config.UploadProperties;
import org.springframework.util.unit.DataSize;

/** Factories for the immutable configuration records, with spec defaults. */
public final class TestProps {

    public static final String CAMERA_URL = "rtsp://192.168.0.94:554/h264/ch1/main/av_stream";

    private TestProps() {
    }

    public static RecordingProperties recording() {
        return recording(Duration.ofMinutes(1), Duration.ofSeconds(30), true,
                new BackoffDefaults(Duration.ofSeconds(2), Duration.ofMinutes(5), 2.0));
    }

    public static RecordingProperties recording(Duration segment, Duration stall, boolean wallclock,
            BackoffDefaults backoff) {
        return new RecordingProperties(Path.of("/usr/bin/ffmpeg"), segment, "tcp", Duration.ofSeconds(10), stall,
                wallclock, backoff);
    }

    public static RecordingProperties recordingWithSegment(Duration segment) {
        return recording(segment, Duration.ofSeconds(30), true,
                new BackoffDefaults(Duration.ofSeconds(2), Duration.ofMinutes(5), 2.0));
    }

    /** cameras: name → storages; every camera uses {@link #CAMERA_URL} with admin/secret. */
    public static CameraProperties cameras(Map<String, List<String>> storagesByCamera) {
        Map<String, CameraConfig> flux = new LinkedHashMap<>();
        storagesByCamera.forEach((name, storages) ->
                flux.put(name, new CameraConfig(new Flux(CAMERA_URL, "admin", "secret"), storages)));
        return new CameraProperties(flux);
    }

    public static CameraProperties camera(String name, String... storages) {
        return cameras(Map.of(name, List.of(storages)));
    }

    public static BufferProperties buffer(Path dir) {
        return new BufferProperties(dir, DataSize.ofMegabytes(200), 70, 90, 50, Duration.ofMinutes(2));
    }

    public static BufferProperties buffer(Path dir, long maxBytes, int fallback, int emergency, int recovery,
            Duration maxWait) {
        return new BufferProperties(dir, DataSize.ofBytes(maxBytes), fallback, emergency, recovery, maxWait);
    }

    public static SpoolProperties spool(Path dir) {
        return new SpoolProperties(dir, DataSize.ofGigabytes(8), Duration.ofHours(1));
    }

    public static SpoolProperties spool(Path dir, long maxBytes) {
        return new SpoolProperties(dir, DataSize.ofBytes(maxBytes), Duration.ofHours(1));
    }

    public static UploadProperties upload(int parallelism, Duration retryInitial, Duration retryMax,
            Duration flushInterval) {
        return new UploadProperties(parallelism, new UploadProperties.RetryBackoff(retryInitial, retryMax, 2.0),
                new UploadProperties.Live(flushInterval));
    }

    public static AlertingProperties alerting(boolean enabled, boolean sendRecovery, boolean sendStartup) {
        return new AlertingProperties(enabled, "jrtsp@maison.local", List.of("owner@example.com"),
                Duration.ofMinutes(5), Duration.ofMinutes(15), 80, Duration.ofHours(6), sendRecovery, sendStartup);
    }

    public static AlertingProperties alerting() {
        return alerting(true, true, true);
    }

    public static StorageConfig ssh(Path privateKey, Path knownHosts) {
        return new StorageConfig(StorageType.SSH, null, "192.168.0.10", 22, "jrtsp", privateKey, null, knownHosts,
                "/data/videos", null, null, null, null, null, false);
    }

    public static StorageConfig minio() {
        return new StorageConfig(StorageType.MINIO, null, null, 22, null, null, null, null, null, null,
                "http://192.168.0.11:9000", "cameras", "access", "secret-key", true);
    }

    public static StorageConfig local(String basePath) {
        return new StorageConfig(StorageType.LOCAL, null, null, 22, null, null, null, null, basePath, null,
                null, null, null, null, false);
    }

    public static StorageConfig withRetention(StorageConfig c, Integer days) {
        return new StorageConfig(c.type(), days, c.host(), c.port(), c.user(), c.privateKey(),
                c.privateKeyPassphrase(), c.knownHosts(), c.basePath(), c.liveStreaming(), c.endpoint(), c.bucket(),
                c.accessKey(), c.secretKey(), c.createBucket());
    }
}

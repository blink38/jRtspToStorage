package org.jrtsptostorage.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.jrtsptostorage.config.CameraProperties.CameraConfig;
import org.jrtsptostorage.config.StorageProperties.StorageConfig;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

/**
 * Cross-field configuration rules (spec §5). Runs at startup and fails fast with every error listed.
 */
@Log4j2
@Component
@RequiredArgsConstructor
public class ConfigurationValidator implements InitializingBean {

    static final Pattern NAME = Pattern.compile("^[a-z0-9_-]+$");
    static final Duration MIN_SEGMENT = Duration.ofSeconds(10);
    static final Duration MAX_SEGMENT = Duration.ofHours(1);

    private final CameraProperties cameras;
    private final StorageProperties storages;
    private final RecordingProperties recording;
    private final BufferProperties buffer;
    private final RetentionProperties retention;

    @Override
    public void afterPropertiesSet() {
        List<String> errors = validate();
        if (!errors.isEmpty()) {
            throw new InvalidConfigurationException(errors);
        }
        if (!isTmpfs(buffer.directory(), Path.of("/proc/mounts"))) {
            log.warn("buffer.directory {} is not a tmpfs: segments will be written to persistent storage",
                    buffer.directory());
        }
    }

    /** Returns every configuration error found (empty when valid). */
    public List<String> validate() {
        List<String> errors = new ArrayList<>();
        validateRecording(errors);
        validateBuffer(errors);
        validateStorages(errors);
        validateCameras(errors);
        return errors;
    }

    private void validateRecording(List<String> errors) {
        Duration d = recording.segmentDuration();
        if (d.compareTo(MIN_SEGMENT) < 0 || d.compareTo(MAX_SEGMENT) > 0) {
            errors.add("recording.segment-duration must be between 10s and 1h (was " + d + ")");
        }
    }

    private void validateBuffer(List<String> errors) {
        int rec = buffer.recoveryThreshold();
        int fb = buffer.fallbackThreshold();
        int em = buffer.emergencyThreshold();
        if (!(rec < fb && fb < em && em <= 100)) {
            errors.add("buffer thresholds must satisfy recovery-threshold < fallback-threshold < "
                    + "emergency-threshold <= 100 (was " + rec + " / " + fb + " / " + em + ")");
        }
        Path dir = buffer.directory();
        if (!Files.isDirectory(dir) || !Files.isWritable(dir)) {
            errors.add("buffer.directory " + dir + " must exist and be writable");
        }
    }

    private void validateStorages(List<String> errors) {
        for (Map.Entry<String, StorageConfig> e : storages.storages().entrySet()) {
            String name = e.getKey();
            StorageConfig s = e.getValue();
            String p = "storages." + name;
            if (!NAME.matcher(name).matches()) {
                errors.add(p + ": storage name must match " + NAME.pattern());
            }
            if (s.type() == null) {
                errors.add(p + ".type is required (ssh, minio or local)");
                continue;
            }
            if (s.retentionDays() != null && s.retentionDays() < 1) {
                errors.add(p + ".retention-days must be >= 1");
            }
            switch (s.type()) {
                case SSH -> validateSsh(p, s, errors);
                case MINIO -> validateMinio(p, s, errors);
                case LOCAL -> validateLocal(p, s, errors);
            }
        }
        if (retention.defaultRetentionDays() < 1) {
            errors.add("retention.default-retention-days must be >= 1");
        }
    }

    private void validateSsh(String p, StorageConfig s, List<String> errors) {
        require(p + ".host", s.host(), errors);
        require(p + ".user", s.user(), errors);
        require(p + ".base-path", s.basePath(), errors);
        if (s.port() < 1 || s.port() > 65535) {
            errors.add(p + ".port must be between 1 and 65535");
        }
        requireReadable(p + ".private-key", s.privateKey(), errors);
        requireReadable(p + ".known-hosts", s.knownHosts(), errors);
    }

    private void validateMinio(String p, StorageConfig s, List<String> errors) {
        require(p + ".endpoint", s.endpoint(), errors);
        require(p + ".bucket", s.bucket(), errors);
        require(p + ".access-key", s.accessKey(), errors);
        require(p + ".secret-key", s.secretKey(), errors);
        if (s.liveStreaming() != null) {
            errors.add(p + ".live-streaming is not supported for minio storages");
        }
    }

    private void validateLocal(String p, StorageConfig s, List<String> errors) {
        require(p + ".base-path", s.basePath(), errors);
        if (s.basePath() != null && !s.basePath().isBlank() && !Path.of(s.basePath()).isAbsolute()) {
            errors.add(p + ".base-path must be an absolute path");
        }
        if (s.liveStreaming() != null) {
            errors.add(p + ".live-streaming is not supported for local storages");
        }
    }

    private void validateCameras(List<String> errors) {
        if (cameras.flux().isEmpty()) {
            errors.add("camera.flux must declare at least one camera");
        }
        for (Map.Entry<String, CameraConfig> e : cameras.flux().entrySet()) {
            String name = e.getKey();
            CameraConfig c = e.getValue();
            String p = "camera.flux." + name;
            if (!NAME.matcher(name).matches()) {
                errors.add(p + ": camera name must match " + NAME.pattern());
            }
            if (c.flux() == null || c.flux().url() == null || c.flux().url().isBlank()) {
                errors.add(p + ".flux.url is required");
            } else {
                String url = c.flux().url();
                if (!url.startsWith("rtsp://")) {
                    errors.add(p + ".flux.url must start with rtsp://");
                } else if (url.substring("rtsp://".length()).split("/", 2)[0].contains("@")) {
                    errors.add(p + ".flux.url must not contain credentials (use flux.user / flux.password)");
                }
            }
            if (c.storages().isEmpty()) {
                errors.add(p + ".storages must list at least one storage");
            }
            for (String storage : c.storages()) {
                if (!storages.storages().containsKey(storage)) {
                    errors.add(p + ".storages references unknown storage '" + storage + "'");
                }
            }
        }
    }

    private static void require(String key, String value, List<String> errors) {
        if (value == null || value.isBlank()) {
            errors.add(key + " is required");
        }
    }

    private static void requireReadable(String key, Path path, List<String> errors) {
        if (path == null) {
            errors.add(key + " is required");
        } else if (!Files.isReadable(path)) {
            errors.add(key + " " + path + " is not readable");
        }
    }

    /** True if {@code dir} is on a tmpfs mount according to {@code mountsFile} (/proc/mounts format). */
    static boolean isTmpfs(Path dir, Path mountsFile) {
        try {
            Path real = dir.toRealPath();
            String best = "";
            String bestType = "";
            for (String line : Files.readAllLines(mountsFile)) {
                String[] f = line.split(" ");
                if (f.length < 3) {
                    continue;
                }
                String mountPoint = f[1].replace("\\040", " ");
                if (real.startsWith(mountPoint) && mountPoint.length() > best.length()) {
                    best = mountPoint;
                    bestType = f[2];
                }
            }
            return "tmpfs".equals(bestType);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }
}

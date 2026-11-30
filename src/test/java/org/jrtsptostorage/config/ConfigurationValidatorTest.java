package org.jrtsptostorage.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jrtsptostorage.config.CameraProperties.CameraConfig;
import org.jrtsptostorage.config.CameraProperties.Flux;
import org.jrtsptostorage.config.StorageProperties.StorageConfig;
import org.jrtsptostorage.testsupport.TestProps;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ConfigurationValidatorTest {

    @TempDir
    Path tmp;

    private Path bufferDir;
    private Path key;
    private Path knownHosts;

    private Map<String, CameraConfig> cameras;
    private Map<String, StorageConfig> storages;
    private RecordingProperties recording;
    private BufferProperties buffer;
    private RetentionProperties retention;

    @BeforeEach
    void validConfiguration() throws IOException {
        bufferDir = Files.createDirectory(tmp.resolve("buffer"));
        key = Files.writeString(tmp.resolve("id_ed25519"), "key");
        knownHosts = Files.writeString(tmp.resolve("known_hosts"), "hosts");
        cameras = new LinkedHashMap<>();
        cameras.put("salon", camera(TestProps.CAMERA_URL, "nas-cache", "minio-local"));
        cameras.put("entree", camera("rtsp://192.168.0.95:554/h264/ch1/main/av_stream", "nas-cache"));
        storages = new LinkedHashMap<>();
        storages.put("nas-cache", TestProps.withRetention(TestProps.ssh(key, knownHosts), 30));
        storages.put("minio-local", TestProps.withRetention(TestProps.minio(), 15));
        recording = TestProps.recording();
        buffer = TestProps.buffer(bufferDir);
        retention = new RetentionProperties("0 30 3 * * *", 30);
    }

    private static CameraConfig camera(String url, String... storages) {
        return new CameraConfig(new Flux(url, "admin", "secret"), List.of(storages));
    }

    private ConfigurationValidator validator() {
        return new ConfigurationValidator(new CameraProperties(cameras), new StorageProperties(storages), recording,
                buffer, retention);
    }

    private List<String> errors() {
        return validator().validate();
    }

    @Test
    void validConfigurationHasNoError() {
        assertThat(errors()).isEmpty();
        assertThatCode(() -> validator().afterPropertiesSet()).doesNotThrowAnyException();
    }

    @Test
    void invalidConfigurationFailsAtStartupListingEveryError() {
        cameras.put("Bad Name", camera("http://x", "unknown"));
        recording = TestProps.recordingWithSegment(Duration.ofSeconds(5));
        assertThatThrownBy(() -> validator().afterPropertiesSet())
                .isInstanceOf(InvalidConfigurationException.class)
                .satisfies(e -> assertThat(((InvalidConfigurationException) e).getErrors()).hasSize(4))
                .hasMessageContaining("Invalid configuration")
                .hasMessageContaining("camera name must match")
                .hasMessageContaining("must start with rtsp://")
                .hasMessageContaining("unknown storage 'unknown'")
                .hasMessageContaining("segment-duration");
    }

    // ------------------------------------------------------------------ names

    @ParameterizedTest
    @ValueSource(strings = {"Salon", "salon cam", "salon.1", "salon/1", "", "café"})
    void invalidCameraName(String name) {
        cameras.put(name, camera(TestProps.CAMERA_URL, "nas-cache"));
        assertThat(errors()).containsExactly("camera.flux." + name + ": camera name must match ^[a-z0-9_-]+$");
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "salon_1", "cam-2", "0"})
    void validCameraNames(String name) {
        cameras.put(name, camera(TestProps.CAMERA_URL, "nas-cache"));
        assertThat(errors()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"NAS", "nas cache", "nas.cache"})
    void invalidStorageName(String name) {
        storages.put(name, TestProps.minio());
        assertThat(errors()).containsExactly("storages." + name + ": storage name must match ^[a-z0-9_-]+$");
    }

    // ------------------------------------------------------------------ camera ↔ storages

    @Test
    void cameraWithoutStorage() {
        cameras.put("garage", camera(TestProps.CAMERA_URL));
        assertThat(errors()).containsExactly("camera.flux.garage.storages must list at least one storage");
    }

    @Test
    void cameraReferencingUnknownStorage() {
        cameras.put("garage", camera(TestProps.CAMERA_URL, "nas-cache", "missing"));
        assertThat(errors()).containsExactly("camera.flux.garage.storages references unknown storage 'missing'");
    }

    @Test
    void noCameraAtAll() {
        cameras.clear();
        assertThat(errors()).containsExactly("camera.flux must declare at least one camera");
    }

    // ------------------------------------------------------------------ URL

    @ParameterizedTest
    @ValueSource(strings = {"http://192.168.0.94/stream", "rtsps://192.168.0.94/x", "192.168.0.94:554/x",
            "RTSP://192.168.0.94/x"})
    void urlMustStartWithRtsp(String url) {
        cameras.put("salon", camera(url, "nas-cache"));
        assertThat(errors()).containsExactly("camera.flux.salon.flux.url must start with rtsp://");
    }

    @ParameterizedTest
    @ValueSource(strings = {"rtsp://admin:secret@192.168.0.94:554/h264", "rtsp://admin@192.168.0.94/h264",
            "rtsp://:pw@192.168.0.94"})
    void urlMustNotContainCredentials(String url) {
        cameras.put("salon", camera(url, "nas-cache"));
        assertThat(errors()).singleElement().asString()
                .contains("must not contain credentials")
                .doesNotContain("secret");
    }

    @Test
    void atSignInPathIsNotCredentials() {
        cameras.put("salon", camera("rtsp://192.168.0.94:554/stream@main", "nas-cache"));
        assertThat(errors()).isEmpty();
    }

    @Test
    void missingUrl() {
        cameras.put("salon", camera(" ", "nas-cache"));
        cameras.put("entree", new CameraConfig(null, List.of("nas-cache")));
        assertThat(errors()).containsExactly("camera.flux.salon.flux.url is required",
                "camera.flux.entree.flux.url is required");
    }

    // ------------------------------------------------------------------ recording / retention

    @ParameterizedTest
    @ValueSource(strings = {"PT9.999S", "PT1H0.001S", "PT0S", "PT2H"})
    void segmentDurationOutOfBounds(String duration) {
        recording = TestProps.recordingWithSegment(Duration.parse(duration));
        assertThat(errors()).singleElement().asString().startsWith("recording.segment-duration must be between");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT10S", "PT1M", "PT1H"})
    void segmentDurationWithinBoundsInclusive(String duration) {
        recording = TestProps.recordingWithSegment(Duration.parse(duration));
        assertThat(errors()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void storageRetentionDaysMustBePositive(int days) {
        storages.put("nas-cache", TestProps.withRetention(TestProps.ssh(key, knownHosts), days));
        storages.put("minio-local", TestProps.withRetention(TestProps.minio(), days));
        assertThat(errors()).containsExactly("storages.nas-cache.retention-days must be >= 1",
                "storages.minio-local.retention-days must be >= 1");
    }

    @Test
    void retentionDaysOfOneIsValid() {
        storages.put("minio-local", TestProps.withRetention(TestProps.minio(), 1));
        assertThat(errors()).isEmpty();
    }

    @Test
    void defaultRetentionDaysMustBePositive() {
        retention = new RetentionProperties("0 30 3 * * *", 0);
        assertThat(errors()).containsExactly("retention.default-retention-days must be >= 1");
    }

    // ------------------------------------------------------------------ storage types

    @Test
    void missingType() {
        storages.put("other", new StorageConfig(null, null, null, 22, null, null, null, null, null, null, null, null,
                null, null, false));
        assertThat(errors()).containsExactly("storages.other.type is required (ssh, minio or local)");
    }

    @Test
    void sshMissingFields() {
        storages.put("nas-cache", new StorageConfig(StorageType.SSH, null, " ", 22, null, null, null, null, null,
                null, null, null, null, null, false));
        assertThat(errors()).containsExactly(
                "storages.nas-cache.host is required",
                "storages.nas-cache.user is required",
                "storages.nas-cache.base-path is required",
                "storages.nas-cache.private-key is required",
                "storages.nas-cache.known-hosts is required");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 65536, -22})
    void sshInvalidPort(int port) {
        StorageConfig s = TestProps.ssh(key, knownHosts);
        storages.put("nas-cache", new StorageConfig(s.type(), null, s.host(), port, s.user(), key, null, knownHosts,
                s.basePath(), null, null, null, null, null, false));
        assertThat(errors()).containsExactly("storages.nas-cache.port must be between 1 and 65535");
    }

    @Test
    void sshUnreadablePrivateKeyAndKnownHosts() {
        storages.put("nas-cache", TestProps.ssh(tmp.resolve("missing_key"), tmp.resolve("missing_hosts")));
        assertThat(errors()).containsExactly(
                "storages.nas-cache.private-key " + tmp.resolve("missing_key") + " is not readable",
                "storages.nas-cache.known-hosts " + tmp.resolve("missing_hosts") + " is not readable");
    }

    @Test
    void sshPrivateKeyWithoutReadPermission() throws IOException {
        assumeThat(System.getProperty("user.name")).isNotEqualTo("root");
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("-w-------"));
        assertThat(errors()).containsExactly("storages.nas-cache.private-key " + key + " is not readable");
    }

    @Test
    void minioMissingFields() {
        storages.put("minio-local", new StorageConfig(StorageType.MINIO, null, null, 22, null, null, null, null,
                null, null, "", null, " ", null, false));
        assertThat(errors()).containsExactly(
                "storages.minio-local.endpoint is required",
                "storages.minio-local.bucket is required",
                "storages.minio-local.access-key is required",
                "storages.minio-local.secret-key is required");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void liveStreamingForbiddenOnMinio(boolean value) {
        StorageConfig m = TestProps.minio();
        storages.put("minio-local", new StorageConfig(m.type(), null, null, 22, null, null, null, null, null, value,
                m.endpoint(), m.bucket(), m.accessKey(), m.secretKey(), true));
        assertThat(errors()).containsExactly("storages.minio-local.live-streaming is not supported for minio storages");
    }

    @Test
    void localStorageIsValidEvenWhenTheDirectoryIsMissing() {
        // a missing directory (disk not mounted) is not a configuration error: the storage is just unreachable
        storages.put("ssd", TestProps.local("/mnt/ssd-not-mounted/jrtsp"));
        assertThat(errors()).isEmpty();
        assertThat(storages.get("ssd").liveStreamingEnabled()).isFalse();
    }

    @Test
    void localStorageRequiresAnAbsoluteBasePath() {
        storages.put("ssd", TestProps.local(null));
        storages.put("rel", TestProps.local("videos"));
        assertThat(errors()).containsExactly(
                "storages.ssd.base-path is required",
                "storages.rel.base-path must be an absolute path");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void liveStreamingForbiddenOnLocal(boolean value) {
        storages.put("ssd", new StorageConfig(StorageType.LOCAL, null, null, 22, null, null, null, null, "/mnt/ssd",
                value, null, null, null, null, false));
        assertThat(errors()).containsExactly("storages.ssd.live-streaming is not supported for local storages");
    }

    @Test
    void liveStreamingAllowedOnSsh() {
        StorageConfig s = TestProps.ssh(key, knownHosts);
        storages.put("nas-cache", new StorageConfig(s.type(), null, s.host(), 22, s.user(), key, null, knownHosts,
                s.basePath(), false, null, null, null, null, false));
        assertThat(errors()).isEmpty();
        assertThat(storages.get("nas-cache").liveStreamingEnabled()).isFalse();
    }

    // ------------------------------------------------------------------ buffer

    @ParameterizedTest
    @ValueSource(strings = {"70,70,90", "50,90,90", "50,95,90", "80,70,90", "50,70,101", "90,70,50"})
    void bufferThresholdsMustBeOrdered(String thresholds) {
        String[] t = thresholds.split(",");
        buffer = TestProps.buffer(bufferDir, 1000, Integer.parseInt(t[1]), Integer.parseInt(t[2]),
                Integer.parseInt(t[0]), Duration.ofMinutes(2));
        assertThat(errors()).singleElement().asString().startsWith("buffer thresholds must satisfy");
    }

    @Test
    void bufferThresholdsEmergencyAt100IsValid() {
        buffer = TestProps.buffer(bufferDir, 1000, 99, 100, 98, Duration.ofMinutes(2));
        assertThat(errors()).isEmpty();
    }

    @Test
    void bufferDirectoryMissing() {
        buffer = TestProps.buffer(tmp.resolve("nope"));
        assertThat(errors()).containsExactly("buffer.directory " + tmp.resolve("nope") + " must exist and be writable");
    }

    @Test
    void bufferDirectoryIsAFile() throws IOException {
        Path file = Files.writeString(tmp.resolve("file"), "x");
        buffer = TestProps.buffer(file);
        assertThat(errors()).containsExactly("buffer.directory " + file + " must exist and be writable");
    }

    @Test
    void bufferDirectoryNotWritable() throws IOException {
        assumeThat(System.getProperty("user.name")).isNotEqualTo("root");
        Files.setPosixFilePermissions(bufferDir, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assertThat(errors()).containsExactly("buffer.directory " + bufferDir + " must exist and be writable");
        } finally {
            Files.setPosixFilePermissions(bufferDir, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    // ------------------------------------------------------------------ tmpfs detection

    @Test
    void isTmpfsWhenLongestMatchingMountIsTmpfs() throws IOException {
        Path real = bufferDir.toRealPath();
        Path mounts = Files.writeString(tmp.resolve("mounts"), String.join("\n",
                "/dev/sda1 / ext4 rw,relatime 0 0",
                "tmpfs " + real + " tmpfs rw,size=204800k 0 0",
                "proc /proc proc rw 0 0") + "\n");
        assertThat(ConfigurationValidator.isTmpfs(bufferDir, mounts)).isTrue();
    }

    @Test
    void isTmpfsForSubdirectoryOfTmpfsMount() throws IOException {
        Path sub = Files.createDirectory(bufferDir.resolve("salon"));
        Path mounts = Files.writeString(tmp.resolve("mounts"), String.join("\n",
                "/dev/sda1 / ext4 rw 0 0",
                "tmpfs " + bufferDir.toRealPath() + " tmpfs rw 0 0"));
        assertThat(ConfigurationValidator.isTmpfs(sub, mounts)).isTrue();
    }

    @Test
    void notTmpfsWhenANestedNonTmpfsMountIsLonger() throws IOException {
        Path real = bufferDir.toRealPath();
        Path mounts = Files.writeString(tmp.resolve("mounts"), String.join("\n",
                "tmpfs " + real.getParent() + " tmpfs rw 0 0",
                "/dev/sdb1 " + real + " ext4 rw 0 0"));
        assertThat(ConfigurationValidator.isTmpfs(bufferDir, mounts)).isFalse();
    }

    @Test
    void notTmpfsWhenOnlyRootMatches() throws IOException {
        Path mounts = Files.writeString(tmp.resolve("mounts"), "/dev/sda1 / ext4 rw 0 0\nbad line\n");
        assertThat(ConfigurationValidator.isTmpfs(bufferDir, mounts)).isFalse();
    }

    @Test
    void prefixOfAnotherDirectoryNameIsNotAMatch() throws IOException {
        // "/x/buffer" must not match a mount point "/x/buf"
        Path real = bufferDir.toRealPath();
        Path mounts = Files.writeString(tmp.resolve("mounts"), "tmpfs " + real.toString().substring(0,
                real.toString().length() - 2) + " tmpfs rw 0 0\n/dev/sda1 / ext4 rw 0 0\n");
        assertThat(ConfigurationValidator.isTmpfs(bufferDir, mounts)).isFalse();
    }

    @Test
    void isTmpfsHandlesEscapedSpacesInMountPoints() throws IOException {
        Path spaced = Files.createDirectory(tmp.resolve("ram disk"));
        String escaped = spaced.toRealPath().toString().replace(" ", "\\040");
        Path mounts = Files.writeString(tmp.resolve("mounts"), "/dev/sda1 / ext4 rw 0 0\ntmpfs " + escaped
                + " tmpfs rw 0 0\n");
        assertThat(ConfigurationValidator.isTmpfs(spaced, mounts)).isTrue();
    }

    @Test
    void isTmpfsFalseWhenMountsFileOrDirectoryMissing() throws IOException {
        Path mounts = Files.writeString(tmp.resolve("mounts"), "tmpfs / tmpfs rw 0 0\n");
        assertThat(ConfigurationValidator.isTmpfs(bufferDir, tmp.resolve("missing"))).isFalse();
        assertThat(ConfigurationValidator.isTmpfs(tmp.resolve("missing-dir"), mounts)).isFalse();
    }

    @Test
    void invalidConfigurationExceptionCopiesErrors() {
        List<String> errors = new java.util.ArrayList<>(List.of("a", "b"));
        InvalidConfigurationException e = new InvalidConfigurationException(errors);
        errors.add("c");
        assertThat(e.getErrors()).containsExactly("a", "b");
        assertThat(e).hasMessage("Invalid configuration:\n - a\n - b");
    }
}

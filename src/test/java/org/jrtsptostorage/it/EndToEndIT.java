package org.jrtsptostorage.it;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jrtsptostorage.it.support.DaemonProperties;
import org.jrtsptostorage.it.support.FakeCamera;
import org.jrtsptostorage.it.support.FakeCamera.Publisher;
import org.jrtsptostorage.it.support.FakeCamera.Variant;
import org.jrtsptostorage.it.support.LocalDirs;
import org.jrtsptostorage.it.support.Mails;
import org.jrtsptostorage.it.support.MinioServer;
import org.jrtsptostorage.it.support.Segments;
import org.jrtsptostorage.it.support.SftpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Scenario 1 (spec §13): every fake camera variant is recorded in 10 s segments and shipped to SFTP and MinIO with
 * the {@code <camera>/yyyy/MM/dd/<camera>_yyyyMMdd_HHmmss.mkv} layout; segments are playable with sane A/V
 * timestamps; the segment being recorded is streamed as {@code .live} on SFTP and replaced by the final file; the
 * local buffer and spool are emptied; the camera password never shows up in logs or e-mails.
 */
class EndToEndIT extends AbstractDaemonIT {

    static final String SFTP = "nas";
    static final String MINIO = "s3";
    static final String BUCKET = "e2e";
    static final LocalDirs DIRS = LocalDirs.create("e2e");
    static final List<Variant> VARIANTS = Arrays.stream(Variant.values()).filter(Variant::isAvailable).toList();

    static final Map<Variant, Publisher> PUBLISHERS = new LinkedHashMap<>();
    static SftpServer sftp;
    static Optional<MinioServer> minio;
    /** {@code .live} keys seen on SFTP while their final segment did not exist yet. */
    static final Set<String> LIVE_SEEN = ConcurrentHashMap.newKeySet();

    @BeforeAll
    static void startInfrastructure() {
        sftp = SftpServer.shared();
        minio = MinioServer.shared();
        for (Variant v : VARIANTS) {
            PUBLISHERS.put(v, FakeCamera.publisher("e2e-" + v.cameraName(), v, DIRS.root()).start());
        }
    }

    @AfterAll
    static void stopPublishers() {
        PUBLISHERS.values().forEach(Publisher::stop);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        DaemonProperties.common(r, DIRS, MAIL);
        DaemonProperties.sftp(r, SFTP, sftp, sftp.knownHosts());
        List<String> storages = new ArrayList<>(List.of(SFTP));
        if (minio.isPresent()) {
            DaemonProperties.minio(r, MINIO, minio.get(), BUCKET);
            storages.add(MINIO);
        }
        for (Variant v : VARIANTS) {
            DaemonProperties.camera(r, v.cameraName(), "e2e-" + v.cameraName(), storages);
        }
    }

    private static List<String> sftpFinal(Variant v) {
        return Segments.finalKeys(sftp.listFiles(), v.cameraName());
    }

    private static List<String> minioFinal(Variant v) {
        return Segments.finalKeys(minio.orElseThrow().listKeys(BUCKET), v.cameraName());
    }

    private static void recordLiveCopies(List<String> files) {
        for (Variant v : VARIANTS) {
            for (String live : Segments.liveKeys(files, v.cameraName())) {
                String finalKey = live.substring(0, live.length() - Segments.LIVE_SUFFIX.length());
                if (!files.contains(finalKey)) {
                    LIVE_SEEN.add(live);
                }
            }
        }
    }

    @Test
    @Order(1)
    void segmentsOfEveryCameraReachEveryStorage() {
        await("3 final segments per camera on every storage").atMost(Duration.ofSeconds(120))
                .pollInterval(Duration.ofSeconds(1))
                .until(() -> {
                    List<String> files = sftp.listFiles();
                    recordLiveCopies(files);
                    return VARIANTS.stream().allMatch(v -> Segments.finalKeys(files, v.cameraName()).size() >= 3
                            && (minio.isEmpty() || minioFinal(v).size() >= 3));
                });
        for (Variant v : VARIANTS) {
            List<String> keys = sftpFinal(v);
            keys.forEach(k -> Segments.assertLayout(k, v.cameraName()));
            if (minio.isPresent()) {
                List<String> s3 = minioFinal(v);
                s3.forEach(k -> Segments.assertLayout(k, v.cameraName()));
                assertThat(s3).as("MinIO keys of %s", v).containsAll(keys.subList(0, 3));
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Variant.class)
    @Order(2)
    void sftpSegmentsArePlayable(Variant variant) {
        assumeTrue(variant.isAvailable(), "libx265 not available in the local ffmpeg");
        List<String> keys = sftpFinal(variant);
        assertThat(keys).hasSizeGreaterThanOrEqualTo(3);
        for (int i = 0; i < keys.size(); i++) {
            Path local = DIRS.scratch().resolve("sftp").resolve(Segments.fileName(keys.get(i)));
            sftp.download(keys.get(i), local);
            // the first segment of a run starts in the middle of a 10 s slot
            Segments.assertPlayable(local, variant, i > 0);
        }
    }

    @ParameterizedTest
    @EnumSource(Variant.class)
    @Order(3)
    void minioSegmentsArePlayable(Variant variant) {
        assumeTrue(minio.isPresent(), "MinIO unavailable: " + MinioServer.unavailableReason());
        assumeTrue(variant.isAvailable(), "libx265 not available in the local ffmpeg");
        List<String> keys = minioFinal(variant);
        assertThat(keys).hasSizeGreaterThanOrEqualTo(3);
        for (int i = 0; i < keys.size(); i++) {
            Path local = DIRS.scratch().resolve("minio").resolve(Segments.fileName(keys.get(i)));
            minio.get().download(BUCKET, keys.get(i), local);
            Segments.assertPlayable(local, variant, i > 0);
        }
    }

    @Test
    @Order(4)
    void liveCopyIsReplacedByTheFinalSegment() {
        if (LIVE_SEEN.isEmpty()) {
            await("a .live copy of a segment being recorded").atMost(Duration.ofSeconds(30))
                    .pollInterval(Duration.ofMillis(500))
                    .until(() -> {
                        recordLiveCopies(sftp.listFiles());
                        return !LIVE_SEEN.isEmpty();
                    });
        }
        await("final segments replace the observed .live copies").atMost(Duration.ofSeconds(60))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> {
                    List<String> files = sftp.listFiles();
                    for (String live : LIVE_SEEN) {
                        String finalKey = live.substring(0, live.length() - Segments.LIVE_SUFFIX.length());
                        assertThat(files).as("final segment of %s", live).contains(finalKey);
                        assertThat(files).as("live copy %s after the final upload", live).doesNotContain(live);
                    }
                });
        assertThat(sftp.listFiles()).as("no temporary upload file left").noneMatch(f -> f.endsWith(".part"));
    }

    @Test
    @Order(5)
    void localBufferAndSpoolAreEmptied() {
        await("only the segment being recorded is kept locally").atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofMillis(500))
                .untilAsserted(() -> {
                    for (Variant v : VARIANTS) {
                        String camera = v.cameraName();
                        assertThat(DIRS.spoolSegments(camera)).as("spool of %s", camera).isEmpty();
                        assertThat(DIRS.allFiles(camera)).as("buffer of %s", camera).hasSizeLessThanOrEqualTo(1);
                    }
                });
    }

    @Test
    @Order(6)
    void noSecretInLogsOrMails(CapturedOutput output) {
        assertThat(Mails.ofType(MAIL, "DAEMON_STARTED")).hasSize(1);
        assertNoPasswordIn(output);
        assertNoPasswordInMails();
        assertThat(output.getAll()).contains("is not a tmpfs");
    }
}

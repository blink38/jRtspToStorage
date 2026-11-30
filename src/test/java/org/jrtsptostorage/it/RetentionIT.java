package org.jrtsptostorage.it;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.jrtsptostorage.it.support.DaemonProperties;
import org.jrtsptostorage.it.support.FakeCamera.Variant;
import org.jrtsptostorage.it.support.Ffprobe;
import org.jrtsptostorage.it.support.LocalDirs;
import org.jrtsptostorage.it.support.MinioServer;
import org.jrtsptostorage.it.support.Segments;
import org.jrtsptostorage.it.support.SftpServer;
import org.jrtsptostorage.it.support.Tools;
import org.jrtsptostorage.util.ClockConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Scenarios 4 and 7: the startup runs of RetentionService and LiveSegmentRecovery against data seeded before the
 * daemon starts.
 * <ul>
 *   <li>Retention (7 days): artificially old day directories / objects are deleted on SFTP and MinIO, recent ones
 *       (cutoff day included) are kept; month and year directories left empty are removed on SFTP.</li>
 *   <li>Recovery: an orphan truncated {@code .live} (older than {@code min-age}, no final file) is remuxed into a
 *       readable final {@code .mkv} and removed; a leftover {@code .live} next to its final file is just deleted.</li>
 * </ul>
 * The configured camera has no publisher: the daemon tolerates it (reconnection loop), alerts are disabled.
 */
class RetentionAndRecoveryIT extends AbstractDaemonIT {

    static final String CAMERA = "retention-cam";
    static final String OTHER = "retired-cam";
    static final String ORPHAN_CAMERA = "recovery-cam";
    static final String BUCKET = "retention";
    static final int RETENTION_DAYS = 7;
    static final LocalDirs DIRS = LocalDirs.create("retention-recovery");
    static final LocalDate TODAY = LocalDate.now(ClockConfiguration.ZONE);
    static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    static SftpServer sftp;
    static Optional<MinioServer> minio;
    static final List<String> OLD = new ArrayList<>();
    static final List<String> RECENT = new ArrayList<>();
    static String orphanKey;
    static String leftoverKey;
    static long leftoverFinalSize;

    static String key(String camera, LocalDate day, int hour) {
        String name = camera + "_" + TS.format(day.atTime(hour, 0)) + ".mkv";
        return "%s/%04d/%02d/%02d/%s".formatted(camera, day.getYear(), day.getMonthValue(), day.getDayOfMonth(), name);
    }

    @BeforeAll
    static void seed() throws IOException {
        sftp = SftpServer.shared();
        minio = MinioServer.shared();

        // retention: cutoff = today - 7 days, strictly older days are deleted
        for (String camera : List.of(CAMERA, OTHER)) {
            OLD.add(key(camera, TODAY.minusYears(2), 10));                // whole year directory goes away
            OLD.add(key(camera, TODAY.minusDays(RETENTION_DAYS + 33), 10)); // previous month(s)
            OLD.add(key(camera, TODAY.minusDays(RETENTION_DAYS + 1), 10));  // day just before the cutoff
            RECENT.add(key(camera, TODAY.minusDays(RETENTION_DAYS), 10));   // cutoff day is kept
            RECENT.add(key(camera, TODAY.minusDays(1), 10));
        }
        Path dummy = Files.write(DIRS.scratch().resolve("dummy.mkv"), new byte[] {1, 2, 3});
        Instant now = Instant.now();
        for (String k : OLD) {
            sftp.put(dummy, k, now);
        }
        for (String k : RECENT) {
            sftp.put(dummy, k, now);
        }
        if (minio.isPresent()) {
            minio.get().createBucket(BUCKET);
            for (String k : OLD) {
                minio.get().put(BUCKET, k, new byte[] {1, 2, 3});
            }
            for (String k : RECENT) {
                minio.get().put(BUCKET, k, new byte[] {1, 2, 3});
            }
        }

        // recovery: a truncated, non-indexed recording left as .live by an interrupted run
        Path full = DIRS.scratch().resolve("full.mkv");
        Tools.Result r = Tools.run(List.of(Tools.ffmpeg().toString(), "-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "testsrc=size=320x240:rate=15", "-f", "lavfi", "-i", "sine=sample_rate=16000",
                "-t", "8", "-c:v", "libx264", "-preset", "ultrafast", "-g", "15", "-c:a", "aac",
                "-f", "matroska", full.toString()), 60);
        assertThat(r.exitCode()).as(r.output()).isZero();
        byte[] bytes = Files.readAllBytes(full);
        Path truncated = Files.write(DIRS.scratch().resolve("truncated.mkv.live"),
                Arrays.copyOf(bytes, bytes.length * 6 / 10));
        LocalDateTime start = LocalDateTime.now(ClockConfiguration.ZONE).minusMinutes(10).withNano(0);
        orphanKey = key(ORPHAN_CAMERA, start.toLocalDate(), 0)
                .replaceAll("_\\d{8}_\\d{6}\\.mkv$", "_" + TS.format(start) + ".mkv");
        Instant tenMinutesAgo = now.minusSeconds(600);
        sftp.put(truncated, orphanKey + Segments.LIVE_SUFFIX, tenMinutesAgo);
        // leftover: the final file exists, the .live is a late write
        leftoverKey = orphanKey.replace(TS.format(start), TS.format(start.minusMinutes(1)));
        sftp.put(full, leftoverKey, tenMinutesAgo);
        sftp.put(truncated, leftoverKey + Segments.LIVE_SUFFIX, tenMinutesAgo);
        leftoverFinalSize = Files.size(full);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        DaemonProperties.common(r, DIRS, MAIL);
        r.add("alerting.enabled", () -> "false");
        DaemonProperties.sftp(r, "nas", sftp, sftp.knownHosts());
        r.add("storages.nas.retention-days", () -> RETENTION_DAYS);
        List<String> storages = new ArrayList<>(List.of("nas"));
        if (minio.isPresent()) {
            DaemonProperties.minio(r, "s3", minio.get(), BUCKET);
            r.add("storages.s3.retention-days", () -> RETENTION_DAYS);
            storages.add("s3");
        }
        DaemonProperties.camera(r, CAMERA, "retention-no-publisher", storages);
    }

    private static String dir(String key, int depth) {
        String[] p = key.split("/");
        return String.join("/", Arrays.copyOf(p, depth));
    }

    @Test
    @Order(1)
    void retentionDeletesOldDaysOnSftpAndRemovesEmptyDirectories() {
        await("old days deleted on SFTP").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500))
                .until(() -> sftp.listFiles().stream().noneMatch(OLD::contains));
        List<String> files = sftp.listFiles();
        assertThat(files).containsAll(RECENT);
        List<String> dirs = sftp.listDirectories();
        for (String old : OLD) {
            assertThat(dirs).as("day directory of %s", old).doesNotContain(dir(old, 4));
        }
        for (String camera : List.of(CAMERA, OTHER)) {
            String oldYear = dir(key(camera, TODAY.minusYears(2), 10), 2);
            assertThat(dirs).as("empty year directory removed").doesNotContain(oldYear);
            String oldMonth = dir(key(camera, TODAY.minusDays(RETENTION_DAYS + 33), 10), 3);
            boolean monthStillUsed = RECENT.stream().anyMatch(k -> k.startsWith(oldMonth + "/"));
            if (!monthStillUsed) {
                assertThat(dirs).as("empty month directory removed").doesNotContain(oldMonth);
            }
        }
        for (String recent : RECENT) {
            assertThat(dirs).contains(dir(recent, 2), dir(recent, 3), dir(recent, 4));
        }
    }

    @Test
    @Order(2)
    void retentionDeletesOldObjectsOnMinio() {
        assumeTrue(minio.isPresent(), "MinIO unavailable: " + MinioServer.unavailableReason());
        await("old objects deleted on MinIO").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500))
                .until(() -> minio.get().listKeys(BUCKET).stream().noneMatch(OLD::contains));
        assertThat(minio.get().listKeys(BUCKET)).containsAll(RECENT);
    }

    @Test
    @Order(3)
    void orphanLiveSegmentIsRepairedIntoAReadableFinalSegment() throws IOException {
        await("orphan .live repaired").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500))
                .until(() -> {
                    List<String> files = sftp.listFiles();
                    return files.contains(orphanKey) && !files.contains(orphanKey + Segments.LIVE_SUFFIX)
                            && !files.contains(leftoverKey + Segments.LIVE_SUFFIX);
                });
        Path repaired = DIRS.scratch().resolve("repaired.mkv");
        sftp.download(orphanKey, repaired);
        Ffprobe.Probe probe = Segments.assertPlayable(repaired, Variant.H264_AAC, false);
        assertThat(probe.duration()).isBetween(2.0, 8.0);

        Path leftover = DIRS.scratch().resolve("leftover.mkv");
        sftp.download(leftoverKey, leftover);
        assertThat(Files.size(leftover)).as("final file next to a leftover .live untouched")
                .isEqualTo(leftoverFinalSize);
        assertThat(sftp.listFiles()).noneMatch(f -> f.endsWith(".part"));
    }
}

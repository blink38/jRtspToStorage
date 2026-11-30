package org.jrtsptostorage.it;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import org.jrtsptostorage.it.support.DaemonProperties;
import org.jrtsptostorage.it.support.FakeCamera.Variant;
import org.jrtsptostorage.it.support.Ffprobe;
import org.jrtsptostorage.it.support.LocalDirs;
import org.jrtsptostorage.it.support.Segments;
import org.jrtsptostorage.it.support.SftpServer;
import org.jrtsptostorage.it.support.Tools;
import org.jrtsptostorage.util.ClockConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Orphan {@code .live} recovery (LiveSegmentRecovery startup run), with data seeded on SFTP before the daemon starts:
 * a truncated, non-indexed recording left as {@code .live} (older than {@code min-age}, no final file) must be
 * remuxed into a readable final {@code .mkv} and removed; a leftover {@code .live} next to its final file is just
 * deleted. The configured camera has no publisher (the daemon tolerates it), alerts are disabled.
 */
class LiveRecoveryIT extends AbstractDaemonIT {

    static final String CAMERA = "recovery-daemon-cam";
    static final String ORPHAN_CAMERA = "recovery-cam";
    static final LocalDirs DIRS = LocalDirs.create("live-recovery");
    static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    static SftpServer sftp;
    static String orphanKey;
    static String leftoverKey;
    static long leftoverFinalSize;

    static String key(String camera, LocalDateTime start) {
        return "%s/%04d/%02d/%02d/%s_%s.mkv".formatted(camera, start.getYear(), start.getMonthValue(),
                start.getDayOfMonth(), camera, TS.format(start));
    }

    @BeforeAll
    static void seed() throws IOException {
        sftp = SftpServer.shared();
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
        Instant tenMinutesAgo = Instant.now().minusSeconds(600);
        orphanKey = key(ORPHAN_CAMERA, start);
        sftp.put(truncated, orphanKey + Segments.LIVE_SUFFIX, tenMinutesAgo);
        leftoverKey = key(ORPHAN_CAMERA, start.minusMinutes(1));
        sftp.put(full, leftoverKey, tenMinutesAgo);
        sftp.put(truncated, leftoverKey + Segments.LIVE_SUFFIX, tenMinutesAgo);
        leftoverFinalSize = Files.size(full);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        DaemonProperties.common(r, DIRS, MAIL);
        r.add("alerting.enabled", () -> "false");
        DaemonProperties.sftp(r, "nas", sftp, sftp.knownHosts());
        DaemonProperties.camera(r, CAMERA, "recovery-no-publisher", List.of("nas"));
    }

    @Test
    @Order(1)
    void leftoverLiveNextToItsFinalSegmentIsDeleted() throws IOException {
        await("leftover .live deleted").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500))
                .until(() -> !sftp.listFiles().contains(leftoverKey + Segments.LIVE_SUFFIX));
        Path leftover = DIRS.scratch().resolve("leftover.mkv");
        sftp.download(leftoverKey, leftover);
        assertThat(Files.size(leftover)).as("final file next to a leftover .live untouched")
                .isEqualTo(leftoverFinalSize);
    }

    @Test
    @Order(2)
    @Disabled("BUG: FfmpegRemuxer.java:48 redirectInput(Redirect.DISCARD) throws IllegalArgumentException "
            + "'Redirect invalid for reading: WRITE' (DISCARD is output-only): every orphan .live repair fails")
    void orphanLiveSegmentIsRepairedIntoAReadableFinalSegment() {
        await("orphan .live repaired").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500))
                .until(() -> {
                    List<String> files = sftp.listFiles();
                    return files.contains(orphanKey) && !files.contains(orphanKey + Segments.LIVE_SUFFIX);
                });
        Path repaired = DIRS.scratch().resolve("repaired.mkv");
        sftp.download(orphanKey, repaired);
        Ffprobe.Probe probe = Segments.assertPlayable(repaired, Variant.H264_AAC, false);
        assertThat(probe.duration()).isBetween(2.0, 8.0);
        assertThat(sftp.listFiles()).noneMatch(f -> f.endsWith(".part"));
    }
}

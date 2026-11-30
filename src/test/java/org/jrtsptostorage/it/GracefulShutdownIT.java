package org.jrtsptostorage.it;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.jrtsptostorage.it.support.DaemonProperties;
import org.jrtsptostorage.it.support.FakeCamera;
import org.jrtsptostorage.it.support.FakeCamera.Publisher;
import org.jrtsptostorage.it.support.FakeCamera.Variant;
import org.jrtsptostorage.it.support.Ffprobe;
import org.jrtsptostorage.it.support.LocalDirs;
import org.jrtsptostorage.it.support.Segments;
import org.jrtsptostorage.it.support.SftpServer;
import org.jrtsptostorage.recording.RecordingStatus;
import org.jrtsptostorage.storage.RemotePathResolver;
import org.jrtsptostorage.util.SegmentName;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Scenario 5 (spec §13): closing the Spring context (SIGTERM) stops ffmpeg gracefully; the segment being recorded is
 * finalised (indexed, readable, as long as the recording) and either uploaded or kept in the disk spool — never left
 * in the RAM buffer.
 */
class GracefulShutdownIT extends AbstractDaemonIT {

    static final String CAMERA = "shutdown-cam";
    static final LocalDirs DIRS = LocalDirs.create("graceful-shutdown");
    static SftpServer sftp;
    static Publisher publisher;

    @Autowired
    ConfigurableApplicationContext context;
    @Autowired
    RecordingStatus recording;

    @BeforeAll
    static void startInfrastructure() {
        sftp = SftpServer.shared();
        publisher = FakeCamera.publisher(CAMERA, Variant.HEVC_AAC.isAvailable() ? Variant.HEVC_AAC : Variant.H264_AAC,
                DIRS.root()).start();
    }

    @AfterAll
    static void stopPublisher() {
        if (publisher != null) {
            publisher.stop();
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        DaemonProperties.common(r, DIRS, MAIL);
        DaemonProperties.sftp(r, "nas", sftp, sftp.knownHosts());
        DaemonProperties.camera(r, CAMERA, CAMERA, List.of("nas"));
    }

    @Test
    @Order(1)
    void lastSegmentIsFinalisedOnShutdown() {
        await("a segment uploaded").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
                .until(() -> !Segments.finalKeys(sftp.listFiles(), CAMERA).isEmpty());
        // stop in the middle of a segment that has been recording for a few seconds
        await("active segment recording for 4 s").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200))
                .until(() -> recording.activeSegment(CAMERA)
                        .flatMap(SegmentName::parse)
                        .map(n -> n.start().plusSeconds(4).isBefore(LocalDateTime.now())
                                && n.start().plusSeconds(7).isAfter(LocalDateTime.now()))
                        .orElse(false));
        SegmentName last = SegmentName.parse(recording.activeSegment(CAMERA).orElseThrow()).orElseThrow();

        context.close();
        LocalDateTime closedAt = LocalDateTime.now();

        String key = RemotePathResolver.remoteKey(last);
        Path spooled = DIRS.spool().resolve(CAMERA).resolve(last.fileName());
        Path local = DIRS.scratch().resolve(last.fileName());
        if (sftp.exists(key)) {
            sftp.download(key, local);
        } else {
            assertThat(spooled).as("last segment neither uploaded nor in the disk spool").exists();
            local = spooled;
        }
        assertThat(DIRS.bufferSegments(CAMERA)).as("RAM buffer evacuated").isEmpty();

        Ffprobe.Probe probe = Segments.assertPlayable(local, publisher.variant(), false);
        double recorded = Duration.between(last.start(), closedAt).toMillis() / 1000.0;
        assertThat(probe.duration()).as("finalised segment covers the recording until shutdown")
                .isGreaterThan(Math.min(recorded, 10) - 4);
        Optional<Path> anyLocal = DIRS.allFiles(CAMERA).stream().filter(Files::isRegularFile).findAny();
        anyLocal.ifPresent(p -> assertThat(p.getParent()).isEqualTo(DIRS.spool().resolve(CAMERA)));
    }
}

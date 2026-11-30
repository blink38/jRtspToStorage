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
import org.springframework.boot.builder.SpringApplicationBuilder;
import com.icegreen.greenmail.junit5.GreenMailExtension;
import com.icegreen.greenmail.util.ServerSetupTest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jrtsptostorage.JRtspToStorageApplication;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Scenario 5 (spec §13): closing the Spring context (SIGTERM) stops ffmpeg gracefully; the segment being recorded is
 * finalised (indexed, readable, as long as the recording) and, the storage being reachable, uploaded during the
 * shutdown drain — never left in the RAM buffer nor in the disk spool.
 */
@Testcontainers(disabledWithoutDocker = true)
class GracefulShutdownIT {

    @RegisterExtension
    static final GreenMailExtension MAIL = new GreenMailExtension(ServerSetupTest.SMTP.dynamicPort())
            .withPerMethodLifecycle(false);

    static final String CAMERA = "shutdown-cam";
    static final LocalDirs DIRS = LocalDirs.create("graceful-shutdown");
    static SftpServer sftp;
    static Publisher publisher;

    @BeforeAll
    static void startInfrastructure() {
        AbstractDaemonIT.requireTools();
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

    /**
     * The daemon is started with SpringApplication rather than {@code @SpringBootTest}: the test closes the context
     * itself, which the Spring test context cache does not support.
     */
    static ConfigurableApplicationContext startDaemon() {
        Map<String, Object> props = new LinkedHashMap<>();
        DynamicPropertyRegistry r = (name, value) -> props.put(name, value.get());
        DaemonProperties.common(r, DIRS, MAIL);
        DaemonProperties.sftp(r, "nas", sftp, sftp.knownHosts());
        DaemonProperties.camera(r, CAMERA, CAMERA, List.of("nas"));
        return new SpringApplicationBuilder(JRtspToStorageApplication.class)
                .run(props.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue())
                        .toArray(String[]::new));
    }

    @Test
    @Order(1)
    void lastSegmentIsFinalisedOnShutdown() {
        ConfigurableApplicationContext context = startDaemon();
        try {
            stopDuringASegmentAndCheckIt(context);
        } finally {
            context.close(); // no-op once closed by the test
        }
    }

    private void stopDuringASegmentAndCheckIt(ConfigurableApplicationContext context) {
        RecordingStatus recording = context.getBean(RecordingStatus.class);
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

        LocalDateTime closedAt = LocalDateTime.now();
        context.close();

        String key = RemotePathResolver.remoteKey(last);
        Path spooled = DIRS.spool().resolve(CAMERA).resolve(last.fileName());
        Path local = DIRS.scratch().resolve(last.fileName());
        // The storage is reachable: the segment finalised by the shutdown must be uploaded during the drain
        // (regression: the scanner used to be stopped before recording and missed it, leaving it in the spool).
        assertThat(sftp.exists(key)).as("last segment uploaded during shutdown").isTrue();
        assertThat(spooled).as("nothing left in the disk spool").doesNotExist();
        sftp.download(key, local);
        assertThat(DIRS.bufferSegments(CAMERA)).as("RAM buffer evacuated").isEmpty();

        Ffprobe.Probe probe = Segments.assertPlayable(local, publisher.variant(), false);
        double recorded = Duration.between(last.start(), closedAt).toMillis() / 1000.0;
        assertThat(probe.duration()).as("finalised segment covers the recording until shutdown")
                .isGreaterThan(Math.min(recorded, 10) - 4);
        Optional<Path> anyLocal = DIRS.allFiles(CAMERA).stream().filter(Files::isRegularFile).findAny();
        anyLocal.ifPresent(p -> assertThat(p.getParent()).isEqualTo(DIRS.spool().resolve(CAMERA)));
    }
}

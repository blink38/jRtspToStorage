package org.jrtsptostorage.it;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.jrtsptostorage.it.support.DaemonProperties;
import org.jrtsptostorage.it.support.FakeCamera;
import org.jrtsptostorage.it.support.FakeCamera.Publisher;
import org.jrtsptostorage.it.support.FakeCamera.Variant;
import org.jrtsptostorage.it.support.LocalDirs;
import org.jrtsptostorage.it.support.Mails;
import org.jrtsptostorage.it.support.Segments;
import org.jrtsptostorage.it.support.SftpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Scenario 2 (spec §13): the camera disappears (publisher stopped) → CAMERA_OFFLINE e-mail after
 * {@code camera-offline-after}; the camera comes back → automatic reconnection, CAMERA_RECOVERED e-mail and new
 * segments. The password never appears in e-mails (which carry the last ffmpeg error) nor in logs.
 */
class CameraOutageIT extends AbstractDaemonIT {

    static final String CAMERA = "outage-cam";
    static final LocalDirs DIRS = LocalDirs.create("camera-outage");
    static final DateTimeFormatter NAME_TS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    static SftpServer sftp;
    static Publisher publisher;

    @BeforeAll
    static void startInfrastructure() {
        sftp = SftpServer.shared();
        publisher = FakeCamera.publisher(CAMERA, Variant.H264_AAC, DIRS.root()).start();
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

    private static List<String> finalKeys() {
        return Segments.finalKeys(sftp.listFiles(), CAMERA);
    }

    @Test
    @Order(1)
    void reconnectsAfterCameraOutageAndSendsOfflineThenRecoveredMails(CapturedOutput output) {
        await("first segment uploaded").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
                .until(() -> !finalKeys().isEmpty());
        assertThat(Mails.ofType(MAIL, "CAMERA_OFFLINE")).isEmpty();

        publisher.stop();
        await("CAMERA_OFFLINE e-mail").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500))
                .until(() -> !Mails.ofType(MAIL, "CAMERA_OFFLINE").isEmpty());
        assertThat(Mails.ofType(MAIL, "CAMERA_RECOVERED")).as("no recovery while the camera is down").isEmpty();
        Mails.Mail offline = Mails.ofType(MAIL, "CAMERA_OFFLINE").get(0);
        assertThat(offline.subject()).isEqualTo("[jRtsp] Caméra " + CAMERA + " hors ligne depuis 4 s");
        assertThat(offline.body()).contains("Dernière erreur");

        // ffmpeg names segments in the system time zone
        LocalDateTime restartedAt = LocalDateTime.now().withNano(0);
        publisher.start();
        await("CAMERA_RECOVERED e-mail").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500))
                .until(() -> !Mails.ofType(MAIL, "CAMERA_RECOVERED").isEmpty());
        assertThat(Mails.ofType(MAIL, "CAMERA_OFFLINE")).as("a single offline alert for one outage").hasSize(1);
        assertThat(Mails.ofType(MAIL, "CAMERA_RECOVERED").get(0).subject())
                .isEqualTo("[jRtsp] Caméra " + CAMERA + " de nouveau en ligne");

        String restartName = CAMERA + "_" + NAME_TS.format(restartedAt.minusSeconds(1)) + ".mkv";
        await("segment recorded after the reconnection uploaded").atMost(Duration.ofSeconds(60))
                .pollInterval(Duration.ofSeconds(1))
                .until(() -> finalKeys().stream().map(Segments::fileName).anyMatch(n -> n.compareTo(restartName) > 0));

        assertNoPasswordInMails();
        assertNoPasswordIn(output);
    }
}

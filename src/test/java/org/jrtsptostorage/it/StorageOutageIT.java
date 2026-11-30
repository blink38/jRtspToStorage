package org.jrtsptostorage.it;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Scenario 3 (spec §13): the SFTP server is stopped → finished segments accumulate locally and move to the disk
 * spool ({@code buffer.max-wait}), STORAGE_UNREACHABLE e-mail; the server is started again → every accumulated
 * segment is uploaded, local copies deleted, STORAGE_RECOVERED e-mail.
 */
class StorageOutageIT extends AbstractDaemonIT {

    static final String CAMERA = "storage-cam";
    static final LocalDirs DIRS = LocalDirs.create("storage-outage");
    static SftpServer sftp;
    static Publisher publisher;

    @BeforeAll
    static void startInfrastructure() {
        sftp = SftpServer.startNew("storage-outage");
        publisher = FakeCamera.publisher(CAMERA, Variant.H264_AAC, DIRS.root()).start();
    }

    @AfterAll
    static void stopInfrastructure() {
        if (publisher != null) {
            publisher.stop();
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        DaemonProperties.common(r, DIRS, MAIL);
        r.add("buffer.max-wait", () -> "5s");
        DaemonProperties.sftp(r, "nas", sftp, sftp.knownHosts());
        DaemonProperties.camera(r, CAMERA, CAMERA, List.of("nas"));
    }

    private static List<String> finalKeys() {
        return Segments.finalKeys(sftp.listFiles(), CAMERA);
    }

    @Test
    @Order(1)
    void segmentsAccumulateDuringTheOutageAndAreAllUploadedAfterIt() {
        await("first segment uploaded").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
                .until(() -> !finalKeys().isEmpty());

        sftp.stop();
        await("STORAGE_UNREACHABLE e-mail and segments in the disk spool").atMost(Duration.ofSeconds(120))
                .pollInterval(Duration.ofSeconds(1))
                .until(() -> !Mails.ofType(MAIL, "STORAGE_UNREACHABLE").isEmpty()
                        && DIRS.spoolSegments(CAMERA).size() >= 2);
        assertThat(Mails.ofType(MAIL, "STORAGE_UNREACHABLE").get(0).subject())
                .startsWith("[jRtsp] Stockage nas injoignable depuis");
        assertThat(Mails.ofType(MAIL, "STORAGE_RECOVERED")).isEmpty();
        Set<String> accumulated = new TreeSet<>();
        DIRS.spoolSegments(CAMERA).forEach(p -> accumulated.add(p.getFileName().toString()));

        sftp.start();
        await("STORAGE_RECOVERED e-mail").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
                .until(() -> !Mails.ofType(MAIL, "STORAGE_RECOVERED").isEmpty());
        await("every accumulated segment uploaded and deleted locally").atMost(Duration.ofSeconds(60))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> {
                    List<String> uploaded = finalKeys().stream().map(Segments::fileName).toList();
                    assertThat(uploaded).containsAll(accumulated);
                    assertThat(DIRS.spoolSegments(CAMERA)).isEmpty();
                    assertThat(DIRS.allFiles(CAMERA)).hasSizeLessThanOrEqualTo(1);
                });

        String caughtUp = finalKeys().stream()
                .filter(k -> accumulated.contains(Segments.fileName(k))).findFirst().orElseThrow();
        Path local = DIRS.scratch().resolve(Segments.fileName(caughtUp));
        sftp.download(caughtUp, local);
        Segments.assertPlayable(local, Variant.H264_AAC, false);
        assertNoPasswordInMails();
    }
}

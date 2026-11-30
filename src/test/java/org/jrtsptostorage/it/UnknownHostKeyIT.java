package org.jrtsptostorage.it;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.jrtsptostorage.it.support.DaemonProperties;
import org.jrtsptostorage.it.support.FakeCamera;
import org.jrtsptostorage.it.support.FakeCamera.Publisher;
import org.jrtsptostorage.it.support.FakeCamera.Variant;
import org.jrtsptostorage.it.support.LocalDirs;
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
 * Scenario 6 (spec §13): {@code known_hosts} lists another key for the SFTP server (unknown host key) → the
 * connection is refused (strict checking, never auto-accepted), nothing is written remotely, segments stay local.
 */
class UnknownHostKeyIT extends AbstractDaemonIT {

    static final String CAMERA = "hostkey-cam";
    static final LocalDirs DIRS = LocalDirs.create("unknown-host-key");
    static SftpServer sftp;
    static Path wrongKnownHosts;
    static Publisher publisher;

    @BeforeAll
    static void startInfrastructure() {
        sftp = SftpServer.shared();
        wrongKnownHosts = sftp.wrongKnownHosts();
        publisher = FakeCamera.publisher(CAMERA, Variant.H264_NO_AUDIO, DIRS.root()).start();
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
        DaemonProperties.sftp(r, "nas", sftp, wrongKnownHosts);
        DaemonProperties.camera(r, CAMERA, CAMERA, List.of("nas"));
    }

    @Test
    @Order(1)
    void connectionIsRefusedAndSegmentsAreKeptLocally(CapturedOutput output) {
        await("two finished segments kept locally after failed uploads").atMost(Duration.ofSeconds(60))
                .pollInterval(Duration.ofSeconds(1))
                .until(() -> DIRS.bufferSegments(CAMERA).size() + DIRS.spoolSegments(CAMERA).size() >= 3
                        && output.getAll().contains("Upload of " + CAMERA + "_"));

        assertThat(sftp.listFiles()).as("nothing written on the server (not even .live/.part)")
                .noneMatch(f -> f.startsWith(CAMERA + "/"));
        assertThat(DIRS.allFiles(CAMERA)).as("no upload marker").noneMatch(p -> p.toString().contains(".uploaded-"));
        assertThat(output.getAll()).contains("Upload of " + CAMERA + "_").contains("to nas failed");
        assertThat(wrongKnownHosts).content().doesNotContain(sftpHostKeyBase64());
    }

    /** The real host key must not have been appended to known_hosts (no auto-accept). */
    private static String sftpHostKeyBase64() {
        try {
            String line = java.nio.file.Files.readAllLines(sftp.knownHosts()).get(0);
            return line.split("\\s+")[2];
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}

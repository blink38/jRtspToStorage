package org.jrtsptostorage.it;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.jrtsptostorage.it.support.DaemonProperties;
import org.jrtsptostorage.it.support.FakeCamera;
import org.jrtsptostorage.it.support.FakeCamera.Publisher;
import org.jrtsptostorage.it.support.FakeCamera.Variant;
import org.jrtsptostorage.it.support.LocalDirs;
import org.jrtsptostorage.it.support.Segments;
import org.jrtsptostorage.it.support.SftpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.awaitility.Awaitility.await;

/**
 * Regression test for virtual-thread carrier starvation: with {@code nproc / 2 + 1} cameras recording, segments of
 * every camera are still uploaded (camera supervisors and ffmpeg runners used to pin every carrier, so uploads,
 * scanner, buffer manager and alerts never ran; two cameras were enough on a Raspberry Pi 3).
 */
class VirtualThreadPinningIT extends AbstractDaemonIT {

    static final int CAMERAS = Runtime.getRuntime().availableProcessors() / 2 + 1;
    static final LocalDirs DIRS = LocalDirs.create("vthread-pinning");
    static final List<Publisher> PUBLISHERS = new ArrayList<>();
    static SftpServer sftp;

    static String camera(int i) {
        return "pin-cam" + i;
    }

    @BeforeAll
    static void startInfrastructure() {
        sftp = SftpServer.shared();
        for (int i = 0; i < CAMERAS; i++) {
            PUBLISHERS.add(FakeCamera.publisher(camera(i), Variant.H264_NO_AUDIO, DIRS.root()).start());
        }
    }

    @AfterAll
    static void stopPublishers() {
        PUBLISHERS.forEach(Publisher::stop);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        DaemonProperties.common(r, DIRS, MAIL);
        DaemonProperties.sftp(r, "nas", sftp, sftp.knownHosts());
        for (int i = 0; i < CAMERAS; i++) {
            DaemonProperties.camera(r, camera(i), camera(i), List.of("nas"));
        }
    }

    @Test
    void segmentsAreUploadedWhileManyCamerasRecord() {
        await("a segment of every camera uploaded").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
                .until(() -> {
                    List<String> files = sftp.listFiles();
                    for (int i = 0; i < CAMERAS; i++) {
                        if (Segments.finalKeys(files, camera(i)).isEmpty()) {
                            return false;
                        }
                    }
                    return true;
                });
    }
}

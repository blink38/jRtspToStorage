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
import org.jrtsptostorage.it.support.VirtualThreadPinningWorkaround;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Uploads keep working when several cameras record. Reproduces the carrier starvation that the other ITs work around
 * (run alone with {@code -Dit.vthread-workaround=false -Dit.test=VirtualThreadPinningIT}): with
 * {@code nproc / 2 + 1} cameras, every virtual-thread carrier is pinned by the camera supervisors and ffmpeg runner
 * threads, so the upload workers never run and nothing reaches the storage until shutdown. On a Raspberry Pi 3
 * (4 cores) two cameras are enough.
 */
@Disabled("BUG: virtual-thread pinning starves the daemon: CameraSupervisor.sleepPoll (synchronized + Object.wait) and "
        + "the ffmpeg runner (Jaffree's synchronized ProcessHandler.execute -> Process.waitFor) each pin a carrier "
        + "for the whole recording; with cameras >= nproc/2 uploads, scanner, buffer manager and alerts never run")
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
        assumeFalse(VirtualThreadPinningWorkaround.ENABLED, "run with -Dit.vthread-workaround=false");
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

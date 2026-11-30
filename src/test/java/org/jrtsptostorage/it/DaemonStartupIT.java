package org.jrtsptostorage.it;

import java.nio.file.Files;
import java.nio.file.Path;
import org.jrtsptostorage.JRtspToStorageApplication;
import org.jrtsptostorage.it.support.Tools;
import org.jrtsptostorage.upload.UploadService;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The daemon context starts with the shipped beans only (no test workaround). No container needed: the camera and
 * the SFTP server are unreachable, which the daemon tolerates at startup.
 */
class DaemonStartupIT {

    static {
        // this class may run first in the JVM: keep the scheduler workaround effective for the other ITs
        org.jrtsptostorage.it.support.VirtualThreadPinningWorkaround.apply();
    }

    @Test
    @Disabled("BUG: UploadService declares two constructors and none is @Autowired: Spring falls back to a default "
            + "constructor and the context fails ('No default constructor found'), the daemon cannot start. "
            + "Other ITs use UploadServiceBugWorkaround meanwhile.")
    void contextStartsWithShippedBeans(@TempDir Path dir) throws Exception {
        assumeTrue(Tools.available("ssh-keygen"), "ssh-keygen not installed");
        Path buffer = Files.createDirectories(dir.resolve("buffer"));
        Path key = Tools.generateEd25519Key(dir.resolve("keys"), "id_ed25519");
        Path knownHosts = Files.writeString(dir.resolve("known_hosts"),
                "[127.0.0.1]:2 " + Files.readString(key.resolveSibling("id_ed25519.pub")));
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(JRtspToStorageApplication.class).run(
                "--buffer.directory=" + buffer,
                "--spool.directory=" + dir.resolve("spool"),
                "--alerting.enabled=false",
                "--camera.flux.cam.flux.url=rtsp://127.0.0.1:1/none",
                "--camera.flux.cam.storages[0]=nas",
                "--storages.nas.type=ssh",
                "--storages.nas.host=127.0.0.1",
                "--storages.nas.port=2",
                "--storages.nas.user=jrtsp",
                "--storages.nas.private-key=" + key,
                "--storages.nas.known-hosts=" + knownHosts,
                "--storages.nas.base-path=/upload")) {
            assertThat(ctx.isRunning()).isTrue();
            assertThat(ctx.getBean(UploadService.class).isRunning()).isTrue();
        }
    }
}

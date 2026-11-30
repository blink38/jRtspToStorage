package org.jrtsptostorage.it;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.jrtsptostorage.it.support.DaemonProperties;
import org.jrtsptostorage.it.support.FakeCamera;
import org.jrtsptostorage.it.support.FakeCamera.Publisher;
import org.jrtsptostorage.it.support.FakeCamera.Variant;
import org.jrtsptostorage.it.support.LocalDirs;
import org.jrtsptostorage.it.support.Mails;
import org.jrtsptostorage.it.support.Segments;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Local directory storage (daemon running on the storage server): segments land under
 * {@code <base-path>/<camera>/yyyy/MM/dd/}, playable, no {@code .part} left; when the disk "disappears" (base
 * directory missing, as with an unmounted disk) segments go to the disk spool and the directory is not recreated;
 * once it is back, everything is caught up.
 */
class LocalStorageIT extends AbstractDaemonIT {

    static final String CAMERA = "local-cam";
    static final LocalDirs DIRS = LocalDirs.create("local-storage");
    static final Path MOUNT = DIRS.root().resolve("ssd");
    static final Path BASE = MOUNT.resolve("jrtsp");
    static final Path UNMOUNTED = DIRS.root().resolve("ssd-unmounted");
    static Publisher publisher;

    @BeforeAll
    static void startInfrastructure() throws IOException {
        Files.createDirectories(BASE);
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
        DaemonProperties.local(r, "ssd", BASE);
        DaemonProperties.camera(r, CAMERA, CAMERA, List.of("ssd"));
    }

    private static List<String> keys() {
        if (!Files.isDirectory(BASE)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(BASE)) {
            return files.filter(Files::isRegularFile).map(p -> BASE.relativize(p).toString()).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> finalKeys() {
        return Segments.finalKeys(keys(), CAMERA);
    }

    @Test
    @Order(1)
    void segmentsAreWrittenWithTheDatedLayout() {
        await("two segments stored").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
                .until(() -> finalKeys().size() >= 2);
        String key = finalKeys().get(0);
        Segments.assertLayout(key, CAMERA);
        Segments.assertPlayable(BASE.resolve(key), Variant.H264_AAC, false);
        assertThat(keys()).noneMatch(k -> k.endsWith(".live"));
        await("local buffer emptied of finished segments").atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(DIRS.allFiles(CAMERA)).hasSizeLessThanOrEqualTo(1));
    }

    @Test
    @Order(2)
    void unmountedDiskSpoolsSegmentsThenCatchesUp() throws IOException {
        Files.move(MOUNT, UNMOUNTED); // the disk disappears: base-path no longer exists
        await("STORAGE_UNREACHABLE e-mail and segments in the disk spool").atMost(Duration.ofSeconds(120))
                .pollInterval(Duration.ofSeconds(1))
                .until(() -> !Mails.ofType(MAIL, "STORAGE_UNREACHABLE").isEmpty()
                        && DIRS.spoolSegments(CAMERA).size() >= 2);
        assertThat(MOUNT).as("base-path never recreated by the daemon").doesNotExist();
        Set<String> accumulated = new TreeSet<>();
        DIRS.spoolSegments(CAMERA).forEach(p -> accumulated.add(p.getFileName().toString()));

        Files.move(UNMOUNTED, MOUNT); // mounted again
        await("STORAGE_RECOVERED e-mail").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
                .until(() -> !Mails.ofType(MAIL, "STORAGE_RECOVERED").isEmpty());
        await("every accumulated segment stored and deleted locally").atMost(Duration.ofSeconds(60))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> {
                    assertThat(finalKeys().stream().map(Segments::fileName).toList()).containsAll(accumulated);
                    assertThat(DIRS.spoolSegments(CAMERA)).isEmpty();
                });
        assertThat(keys()).noneMatch(k -> k.endsWith(".part"));
        assertNoPasswordInMails();
    }
}

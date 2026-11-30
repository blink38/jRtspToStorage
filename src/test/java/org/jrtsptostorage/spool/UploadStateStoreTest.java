package org.jrtsptostorage.spool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jrtsptostorage.testsupport.TestProps;
import org.jrtsptostorage.util.SegmentName;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UploadStateStoreTest {

    private static final SegmentName NAME = new SegmentName("salon", LocalDateTime.of(2026, 11, 29, 18, 45));

    @TempDir
    Path tmp;

    private Path buffer;
    private Path spool;
    private UploadStateStore store;

    @BeforeEach
    void setUp() {
        buffer = tmp.resolve("buffer");
        spool = tmp.resolve("spool");
        store = new UploadStateStore(TestProps.buffer(buffer), TestProps.spool(spool));
    }

    private Path create(Path root, SegmentName name, int size) throws IOException {
        Path dir = Files.createDirectories(root.resolve(name.camera()));
        return Files.write(dir.resolve(name.fileName()), new byte[size]);
    }

    @Test
    void directoriesPerCamera() {
        assertThat(store.bufferDirectory("salon")).isEqualTo(buffer.resolve("salon"));
        assertThat(store.spoolDirectory("salon")).isEqualTo(spool.resolve("salon"));
    }

    @Test
    void locatePrefersBufferThenSpool() throws IOException {
        assertThat(store.locate(NAME)).isEmpty();
        Path inSpool = create(spool, NAME, 10);
        assertThat(store.locate(NAME)).contains(inSpool);
        Path inBuffer = create(buffer, NAME, 10);
        assertThat(store.locate(NAME)).contains(inBuffer);
    }

    @Test
    void markersPerStorage() throws IOException {
        Path file = create(buffer, NAME, 10);
        assertThat(store.isUploaded(NAME, "nas")).isFalse();
        assertThat(store.uploadedStorages(NAME)).isEmpty();
        store.markUploaded(NAME, "nas");
        store.markUploaded(NAME, "nas"); // idempotent
        store.markUploaded(NAME, "minio-local");
        assertThat(file.resolveSibling("salon_20261129_184500.mkv.uploaded-nas")).exists();
        assertThat(store.isUploaded(NAME, "nas")).isTrue();
        assertThat(store.isUploaded(NAME, "other")).isFalse();
        assertThat(store.uploadedStorages(NAME)).containsExactly("minio-local", "nas");
        assertThat(store.isFullyUploaded(NAME, Set.of("nas", "minio-local"))).isTrue();
        assertThat(store.isFullyUploaded(NAME, Set.of("nas", "other"))).isFalse();
    }

    @Test
    void markersOfAnotherSegmentAreIgnored() throws IOException {
        create(buffer, NAME, 10);
        SegmentName other = new SegmentName("salon", NAME.start().plusMinutes(1));
        create(buffer, other, 10);
        store.markUploaded(other, "nas");
        assertThat(store.uploadedStorages(NAME)).isEmpty();
        assertThat(store.uploadedStorages(other)).containsExactly("nas");
    }

    @Test
    void markUploadedIsNoOpWhenTheSegmentIsGone() {
        store.markUploaded(NAME, "nas");
        assertThat(store.isUploaded(NAME, "nas")).isFalse();
        assertThat(store.uploadedStorages(NAME)).isEmpty();
        assertThat(store.isFullyUploaded(NAME, Set.of("nas"))).isFalse();
    }

    @Test
    void moveToSpoolMovesFileAndMarkers() throws IOException {
        Path src = create(buffer, NAME, 1234);
        store.markUploaded(NAME, "nas");
        Path target = store.moveToSpool(NAME).orElseThrow();
        assertThat(target).isEqualTo(spool.resolve("salon").resolve(NAME.fileName()));
        assertThat(target).hasSize(1234);
        assertThat(src).doesNotExist();
        assertThat(src.resolveSibling(NAME.fileName() + ".uploaded-nas")).doesNotExist();
        assertThat(target.resolveSibling(NAME.fileName() + ".uploaded-nas")).exists();
        assertThat(target.resolveSibling(NAME.fileName() + UploadStateStore.MOVING_SUFFIX)).doesNotExist();
        assertThat(store.locate(NAME)).contains(target);
        assertThat(store.isUploaded(NAME, "nas")).isTrue();
    }

    @Test
    void moveToSpoolWhenAlreadyInSpoolOrMissing() throws IOException {
        assertThat(store.moveToSpool(NAME)).isEmpty();
        Path inSpool = create(spool, NAME, 10);
        assertThat(store.moveToSpool(NAME)).contains(inSpool);
    }

    @Test
    void moveToSpoolOverwritesAStaleSpoolCopy() throws IOException {
        create(spool, NAME, 5);
        create(buffer, NAME, 50);
        assertThat(store.moveToSpool(NAME).orElseThrow()).hasSize(50);
    }

    @Test
    void moveToSpoolFailureIsReported() throws IOException {
        create(buffer, NAME, 10);
        Files.createDirectories(spool);
        Files.writeString(spool.resolve("salon"), "not a directory");
        assertThatThrownBy(() -> store.moveToSpool(NAME)).isInstanceOf(UncheckedIOException.class);
        assertThat(store.locate(NAME)).contains(buffer.resolve("salon").resolve(NAME.fileName()));
    }

    @Test
    void deleteRemovesFileAndMarkersEverywhere() throws IOException {
        Path a = create(buffer, NAME, 100);
        Path b = create(spool, NAME, 30);
        store.markUploaded(NAME, "nas");
        Files.createFile(b.resolveSibling(NAME.fileName() + ".uploaded-minio"));
        Path otherFile = Files.write(a.resolveSibling("salon_20261129_184600.mkv"), new byte[1]);
        assertThat(store.delete(NAME)).isEqualTo(130);
        assertThat(a.getParent()).isDirectoryNotContaining(p -> p.getFileName().toString().startsWith(NAME.fileName()));
        assertThat(b.getParent()).isEmptyDirectory();
        assertThat(otherFile).exists();
        assertThat(store.locate(NAME)).isEmpty();
        assertThat(store.delete(NAME)).isZero();
    }

    @Test
    void deleteWithoutDirectoriesFreesNothing() {
        assertThat(store.delete(NAME)).isZero();
    }

    /** markUploaded running concurrently with moveToSpool must never lose a marker. */
    @Test
    void concurrentMarkAndMoveNeverLosesAMarker() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            for (int i = 0; i < 200; i++) {
                SegmentName name = new SegmentName("salon", NAME.start().plusMinutes(i));
                create(buffer, name, 64);
                CyclicBarrier barrier = new CyclicBarrier(3);
                List<Future<?>> futures = new ArrayList<>();
                futures.add(pool.submit(() -> {
                    barrier.await();
                    store.markUploaded(name, "nas");
                    return null;
                }));
                futures.add(pool.submit(() -> {
                    barrier.await();
                    store.markUploaded(name, "minio");
                    return null;
                }));
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return store.moveToSpool(name);
                }));
                for (Future<?> f : futures) {
                    f.get();
                }
                Path moved = spool.resolve("salon").resolve(name.fileName());
                assertThat(moved).exists();
                assertThat(store.uploadedStorages(name)).as("markers of %s", name).containsExactly("minio", "nas");
                assertThat(moved.resolveSibling(name.fileName() + ".uploaded-nas")).exists();
            }
            assertThat(buffer.resolve("salon")).isEmptyDirectory();
        } finally {
            pool.shutdownNow();
        }
    }
}

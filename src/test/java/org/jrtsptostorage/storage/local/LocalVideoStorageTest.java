package org.jrtsptostorage.storage.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.Stream;
import org.jrtsptostorage.storage.StorageException;
import org.jrtsptostorage.testsupport.TestProps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalVideoStorageTest {

    @TempDir
    Path tmp;

    private LocalVideoStorage storage(Path root) {
        return new LocalVideoStorage("ssd", TestProps.local(root.toString()));
    }

    private Path segment(String content) throws IOException {
        return Files.writeString(tmp.resolve("local-" + content.hashCode() + ".mkv"), content);
    }

    @Test
    void uploadCreatesTheDatedLayoutAndLeavesNoPartFile() throws Exception {
        Path root = Files.createDirectory(tmp.resolve("videos"));
        LocalVideoStorage s = storage(root);
        s.upload(segment("abc"), "salon/2026/11/29/salon_20261129_184500.mkv");
        Path target = root.resolve("salon/2026/11/29/salon_20261129_184500.mkv");
        assertThat(target).hasContent("abc");
        assertThat(target.resolveSibling("salon_20261129_184500.mkv.part")).doesNotExist();
        assertThat(s.name()).isEqualTo("ssd");
    }

    @Test
    void uploadReplacesAnExistingFileAndAStalePart() throws Exception {
        Path root = Files.createDirectory(tmp.resolve("videos"));
        Path dir = Files.createDirectories(root.resolve("salon/2026/11/29"));
        Files.writeString(dir.resolve("salon_20261129_184500.mkv"), "old");
        Files.writeString(dir.resolve("salon_20261129_184500.mkv.part"), "stale partial content");
        storage(root).upload(segment("new"), "salon/2026/11/29/salon_20261129_184500.mkv");
        assertThat(dir.resolve("salon_20261129_184500.mkv")).hasContent("new");
        assertThat(dir.resolve("salon_20261129_184500.mkv.part")).doesNotExist();
    }

    @Test
    void missingBaseDirectoryIsUnreachableAndNeverCreated() throws Exception {
        // disk not mounted: <mount>/jrtsp does not exist; writing must not fill the root filesystem
        Path root = tmp.resolve("mnt/ssd/jrtsp");
        LocalVideoStorage s = storage(root);
        assertThat(s.isReachable()).isFalse();
        assertThatThrownBy(() -> s.upload(segment("x"), "salon/2026/11/29/salon_20261129_184500.mkv"))
                .isInstanceOf(StorageException.class).hasMessageContaining("missing or not writable");
        assertThatThrownBy(() -> s.deleteOlderThan(LocalDate.of(2026, 11, 1)))
                .isInstanceOf(StorageException.class);
        assertThat(tmp.resolve("mnt")).doesNotExist();

        Files.createDirectories(root); // disk mounted again
        assertThat(s.isReachable()).isTrue();
        s.upload(segment("x"), "salon/2026/11/29/salon_20261129_184500.mkv");
        assertThat(root.resolve("salon/2026/11/29/salon_20261129_184500.mkv")).exists();
    }

    @Test
    void readOnlyBaseDirectoryIsUnreachable() throws Exception {
        assumeThat(System.getProperty("user.name")).isNotEqualTo("root");
        Path root = Files.createDirectory(tmp.resolve("videos"));
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assertThat(storage(root).isReachable()).isFalse();
        } finally {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void keysEscapingTheBaseDirectoryAreRejected() throws Exception {
        Path root = Files.createDirectory(tmp.resolve("videos"));
        LocalVideoStorage s = storage(root);
        Path file = segment("x");
        assertThatThrownBy(() -> s.upload(file, "../evil.mkv")).isInstanceOf(StorageException.class)
                .hasMessageContaining("invalid key");
        assertThatThrownBy(() -> s.upload(file, "")).isInstanceOf(StorageException.class);
        assertThat(tmp.resolve("evil.mkv")).doesNotExist();
    }

    @Test
    void missingSourceFileFailsWithoutLeavingAPart() throws Exception {
        Path root = Files.createDirectory(tmp.resolve("videos"));
        assertThatThrownBy(() -> storage(root).upload(tmp.resolve("absent.mkv"),
                "salon/2026/11/29/salon_20261129_184500.mkv")).isInstanceOf(StorageException.class);
        try (Stream<Path> all = Files.walk(root)) {
            assertThat(all.filter(Files::isRegularFile)).isEmpty();
        }
    }

    @Test
    void retentionDeletesDaysBeforeCutoffByPathAndPrunesEmptyParents() throws Exception {
        Path root = Files.createDirectory(tmp.resolve("videos"));
        for (String key : List.of(
                "salon/2026/10/31/salon_20261031_235950.mkv",
                "salon/2026/11/01/salon_20261101_000000.mkv",
                "salon/2026/11/01/salon_20261101_000010.mkv",
                "salon/2026/11/02/salon_20261102_000000.mkv",
                "entree/2025/12/31/entree_20251231_120000.mkv")) {
            Path p = root.resolve(key);
            Files.createDirectories(p.getParent());
            Files.writeString(p, "x"); // mtime = now: the date comes from the path
        }
        Files.createDirectories(root.resolve("not-a-camera!/2020/01/01"));
        Files.writeString(root.resolve("README.txt"), "kept");

        assertThat(storage(root).deleteOlderThan(LocalDate.of(2026, 11, 2))).isEqualTo(4);

        assertThat(root.resolve("salon/2026/11/02/salon_20261102_000000.mkv")).exists();
        assertThat(root.resolve("salon/2026/11/01")).doesNotExist();
        assertThat(root.resolve("salon/2026/10")).doesNotExist();
        assertThat(root.resolve("entree/2025")).doesNotExist();
        assertThat(root.resolve("not-a-camera!/2020/01/01")).exists();
        assertThat(root.resolve("README.txt")).exists();
    }
}

package org.jrtsptostorage.it.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * Per-test-class working directories under {@code target/it-work}: the daemon's buffer (a plain directory, not a
 * tmpfs: the daemon logs a WARN, as expected) and disk spool, plus scratch space for downloads.
 */
public record LocalDirs(Path root, Path buffer, Path spool, Path scratch) {

    public static Path workRoot() {
        return Path.of("target", "it-work").toAbsolutePath();
    }

    public static LocalDirs create(String name) {
        Path root = workRoot().resolve(name + "-" + System.currentTimeMillis());
        LocalDirs dirs = new LocalDirs(root, root.resolve("buffer"), root.resolve("spool"), root.resolve("scratch"));
        try {
            Files.createDirectories(dirs.buffer);
            Files.createDirectories(dirs.spool);
            Files.createDirectories(dirs.scratch);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return dirs;
    }

    /** Segment files ({@code <camera>_*.mkv}) of a camera in the buffer directory, sorted by name. */
    public List<Path> bufferSegments(String camera) {
        return segments(buffer.resolve(camera), camera);
    }

    /** Segment files of a camera in the spool directory, sorted by name. */
    public List<Path> spoolSegments(String camera) {
        return segments(spool.resolve(camera), camera);
    }

    /** Every file (segments, markers, temp files) of a camera in buffer and spool. */
    public List<Path> allFiles(String camera) {
        return Stream.concat(files(buffer.resolve(camera)).stream(), files(spool.resolve(camera)).stream()).toList();
    }

    private static List<Path> segments(Path dir, String camera) {
        return files(dir).stream()
                .filter(p -> {
                    String n = p.getFileName().toString();
                    return n.startsWith(camera + "_") && n.endsWith(".mkv");
                })
                .toList();
    }

    private static List<Path> files(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }
}

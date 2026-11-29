package org.jrtsptostorage.spool;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.jrtsptostorage.util.SegmentName;

/** Local segment file listing helpers (pure file-system reads, no state). */
public final class SegmentFiles {

    /** A segment file seen on disk. */
    public record LocalSegment(SegmentName name, Path path, long size, Instant lastModified) {
    }

    private static final Comparator<LocalSegment> BY_START = Comparator.comparing(s -> s.name().start());

    private SegmentFiles() {
    }

    /**
     * Segment files of {@code camera} directly in {@code dir} (regular {@code <camera>_yyyyMMdd_HHmmss.mkv} files
     * only: markers, {@code .moving} and {@code .part} files are ignored), oldest first. Empty if the directory
     * does not exist; files vanishing during the listing are skipped.
     */
    public static List<LocalSegment> list(Path dir, String camera) {
        List<LocalSegment> result = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return result;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, camera + "_*" + SegmentName.EXTENSION)) {
            for (Path p : ds) {
                Optional<SegmentName> name = SegmentName.parse(p).filter(n -> n.camera().equals(camera));
                if (name.isEmpty()) {
                    continue;
                }
                try {
                    BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class);
                    if (attrs.isRegularFile()) {
                        result.add(new LocalSegment(name.get(), p, attrs.size(), attrs.lastModifiedTime().toInstant()));
                    }
                } catch (NoSuchFileException vanished) {
                    // moved or deleted meanwhile
                }
            }
        } catch (NoSuchFileException vanished) {
            return result;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        result.sort(BY_START);
        return result;
    }

    /** Segments of {@code camera} in both directories, deduplicated by name (first directory wins), oldest first. */
    public static List<LocalSegment> list(Collection<Path> dirs, String camera) {
        Map<SegmentName, LocalSegment> byName = new LinkedHashMap<>();
        for (Path dir : dirs) {
            for (LocalSegment s : list(dir, camera)) {
                byName.putIfAbsent(s.name(), s);
            }
        }
        List<LocalSegment> result = new ArrayList<>(byName.values());
        result.sort(BY_START);
        return result;
    }

    /** Newest segment of a list sorted oldest first. */
    public static Optional<LocalSegment> newest(List<LocalSegment> sorted) {
        return sorted.isEmpty() ? Optional.empty() : Optional.of(sorted.get(sorted.size() - 1));
    }

    /**
     * Spec §7: a segment is finished if a newer segment exists for the same camera or no ffmpeg runs for it.
     *
     * @param all       every segment of the camera (buffer + spool), oldest first
     * @param recording whether an ffmpeg process runs for the camera
     */
    public static boolean isFinished(LocalSegment segment, List<LocalSegment> all, boolean recording) {
        return !recording || newest(all).map(n -> !n.name().equals(segment.name())).orElse(true);
    }

    /** Total size of the regular files under {@code root} (0 if missing); unreadable entries are skipped. */
    public static long totalSize(Path root) {
        if (!Files.exists(root)) {
            return 0;
        }
        AtomicLong total = new AtomicLong();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) {
                        total.addAndGet(attrs.size());
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return total.get();
    }
}

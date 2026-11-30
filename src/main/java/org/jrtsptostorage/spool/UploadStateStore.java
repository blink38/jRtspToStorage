package org.jrtsptostorage.spool;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import lombok.extern.log4j.Log4j2;
import org.jrtsptostorage.config.BufferProperties;
import org.jrtsptostorage.config.SpoolProperties;
import org.jrtsptostorage.util.SegmentName;
import org.springframework.stereotype.Component;

/**
 * Per-storage upload state, persisted as marker files next to the segment
 * ({@code salon_20261129_184500.mkv.uploaded-nas-cache}). A segment lives either in
 * {@code <buffer>/<camera>/} (tmpfs) or in {@code <spool>/<camera>/} (disk); all operations on one segment are
 * serialised so a move to the spool never loses a marker written concurrently by an upload.
 */
@Log4j2
@Component
public class UploadStateStore {

    static final String MARKER_INFIX = ".uploaded-";
    static final String MOVING_SUFFIX = ".moving";

    private final Path bufferDir;
    private final Path spoolDir;
    private final ConcurrentHashMap<SegmentName, ReentrantLock> locks = new ConcurrentHashMap<>();

    public UploadStateStore(BufferProperties buffer, SpoolProperties spool) {
        this.bufferDir = buffer.directory();
        this.spoolDir = spool.directory();
    }

    public Path bufferDirectory(String camera) {
        return bufferDir.resolve(camera);
    }

    public Path spoolDirectory(String camera) {
        return spoolDir.resolve(camera);
    }

    /** Current location of the segment file (buffer first, then spool). */
    public Optional<Path> locate(SegmentName name) {
        return withLock(name, () -> locateUnlocked(name));
    }

    public boolean isUploaded(SegmentName name, String storage) {
        return withLock(name, () -> locateUnlocked(name)
                .map(p -> Files.exists(marker(p, storage)))
                .orElse(false));
    }

    public Set<String> uploadedStorages(SegmentName name) {
        return withLock(name, () -> locateUnlocked(name).map(UploadStateStore::readMarkers).orElseGet(Set::of));
    }

    /** Records a successful upload. No-op if the segment no longer exists locally. */
    public void markUploaded(SegmentName name, String storage) {
        withLock(name, () -> {
            locateUnlocked(name).ifPresent(p -> {
                try {
                    Files.createFile(marker(p, storage));
                } catch (java.nio.file.FileAlreadyExistsException ignored) {
                    // already marked
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            return null;
        });
    }

    /** True if every storage in {@code storages} has confirmed this segment. */
    public boolean isFullyUploaded(SegmentName name, Set<String> storages) {
        return uploadedStorages(name).containsAll(storages);
    }

    /** Deletes the segment and its markers wherever it is. Returns the freed size in bytes. */
    public long delete(SegmentName name) {
        long freed = withLock(name, () -> {
            long size = 0;
            for (Path dir : new Path[] {bufferDirectory(name.camera()), spoolDirectory(name.camera())}) {
                Path file = dir.resolve(name.fileName());
                try {
                    for (Path related : related(file)) {
                        size += related.equals(file) ? Files.size(related) : 0;
                        Files.deleteIfExists(related);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            return size;
        });
        // drop the lock entry only if nobody holds or waits for it, so concurrent callers never get two locks
        locks.computeIfPresent(name, (n, l) -> l.isLocked() || l.hasQueuedThreads() ? l : null);
        return freed;
    }

    /**
     * Moves the segment and its markers from the RAM buffer to the disk spool (copy to {@code .moving}, then
     * rename, so the scanner never sees a partial file). Returns the new path; no-op if already in the spool.
     */
    public Optional<Path> moveToSpool(SegmentName name) {
        return withLock(name, () -> {
            Path src = bufferDirectory(name.camera()).resolve(name.fileName());
            Path targetDir = spoolDirectory(name.camera());
            Path target = targetDir.resolve(name.fileName());
            if (!Files.exists(src)) {
                return Files.exists(target) ? Optional.of(target) : Optional.<Path>empty();
            }
            try {
                Files.createDirectories(targetDir);
                for (Path related : related(src)) {
                    if (!related.equals(src)) {
                        Files.copy(related, targetDir.resolve(related.getFileName()),
                                StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                Path tmp = targetDir.resolve(name.fileName() + MOVING_SUFFIX);
                Files.copy(src, tmp, StandardCopyOption.REPLACE_EXISTING);
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                for (Path related : related(src)) {
                    Files.deleteIfExists(related);
                }
                log.info("Moved segment {} to disk spool", name);
                return Optional.of(target);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private Optional<Path> locateUnlocked(SegmentName name) {
        Path inBuffer = bufferDirectory(name.camera()).resolve(name.fileName());
        if (Files.exists(inBuffer)) {
            return Optional.of(inBuffer);
        }
        Path inSpool = spoolDirectory(name.camera()).resolve(name.fileName());
        return Files.exists(inSpool) ? Optional.of(inSpool) : Optional.empty();
    }

    private static Path marker(Path segment, String storage) {
        return segment.resolveSibling(segment.getFileName() + MARKER_INFIX + storage);
    }

    private static Set<String> readMarkers(Path segment) {
        Set<String> result = new TreeSet<>();
        String prefix = segment.getFileName() + MARKER_INFIX;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(segment.getParent(), prefix + "*")) {
            ds.forEach(p -> result.add(p.getFileName().toString().substring(prefix.length())));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return result;
    }

    /** The segment file followed by its marker files (only existing ones). */
    private static Set<Path> related(Path segment) throws IOException {
        Set<Path> result = new java.util.LinkedHashSet<>();
        if (!Files.isDirectory(segment.getParent())) {
            return result;
        }
        if (Files.exists(segment)) {
            result.add(segment);
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(segment.getParent(),
                segment.getFileName() + MARKER_INFIX + "*")) {
            ds.forEach(result::add);
        }
        return result;
    }

    private <T> T withLock(SegmentName name, Supplier<T> action) {
        ReentrantLock lock = locks.computeIfAbsent(name, n -> new ReentrantLock());
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }
}

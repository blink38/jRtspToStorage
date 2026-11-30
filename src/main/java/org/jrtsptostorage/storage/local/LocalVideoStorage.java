package org.jrtsptostorage.storage.local;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lombok.extern.log4j.Log4j2;
import org.jrtsptostorage.config.StorageProperties.StorageConfig;
import org.jrtsptostorage.storage.RemotePathResolver;
import org.jrtsptostorage.storage.StorageException;
import org.jrtsptostorage.storage.VideoStorage;

/**
 * Storage in a local directory, typically a disk mounted on the machine running the daemon. Segments land under
 * {@code <base-path>/<camera>/yyyy/MM/dd/}.
 *
 * <p>The base directory is never created by the daemon: when the disk is not mounted, the directory (which should
 * be a sub-directory of the mount point) is missing, the storage is unreachable and segments go to the spool instead
 * of silently filling the root filesystem.
 */
@Log4j2
public class LocalVideoStorage implements VideoStorage {

    static final String PART_SUFFIX = ".part";
    private static final Pattern CAMERA_DIR = Pattern.compile("^[a-z0-9_-]+$");
    private static final Pattern YEAR_DIR = Pattern.compile("^\\d{4}$");
    private static final Pattern MONTH_OR_DAY_DIR = Pattern.compile("^\\d{2}$");

    private final String name;
    private final Path root;

    public LocalVideoStorage(String name, StorageConfig config) {
        this.name = name;
        this.root = Path.of(config.basePath()).toAbsolutePath().normalize();
        if (!isReachable()) {
            log.warn("Storage {}: {} is missing or not writable (disk not mounted?); segments will be spooled",
                    name, root);
        }
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public void upload(Path localFile, String remoteKey) throws StorageException {
        requireRoot();
        Path target = resolve(remoteKey);
        Path part = target.resolveSibling(target.getFileName() + PART_SUFFIX);
        try {
            Files.createDirectories(target.getParent());
            try (FileChannel in = FileChannel.open(localFile, StandardOpenOption.READ);
                    FileChannel out = FileChannel.open(part, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                            StandardOpenOption.TRUNCATE_EXISTING)) {
                long size = in.size();
                long copied = 0;
                while (copied < size) {
                    copied += in.transferTo(copied, size - copied, out);
                }
                // the local copy is deleted right after: make sure the bytes are on the disk first
                out.force(true);
            }
            long expected = Files.size(localFile);
            long actual = Files.size(part);
            if (actual != expected) {
                throw new StorageException("Storage " + name + ": size mismatch for " + remoteKey + " (" + actual
                        + " bytes written, " + expected + " expected)");
            }
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            deleteQuietly(part);
            throw new StorageException("Storage " + name + ": cannot write " + remoteKey + ": " + e, e);
        } catch (StorageException e) {
            deleteQuietly(part);
            throw e;
        }
    }

    @Override
    public int deleteOlderThan(LocalDate cutoff) throws StorageException {
        requireRoot();
        int deleted = 0;
        try {
            for (Path camera : subDirs(root, CAMERA_DIR)) {
                for (Path year : subDirs(camera, YEAR_DIR)) {
                    for (Path month : subDirs(year, MONTH_OR_DAY_DIR)) {
                        for (Path day : subDirs(month, MONTH_OR_DAY_DIR)) {
                            String key = root.relativize(day).toString().replace('\\', '/');
                            Optional<LocalDate> date = RemotePathResolver.dateOf(key);
                            if (date.isPresent() && date.get().isBefore(cutoff)) {
                                int n = deleteRecursively(day);
                                log.debug("Retention {}: deleted {} ({} files)", name, key, n);
                                deleted += n;
                            }
                        }
                        removeIfEmpty(month);
                    }
                    removeIfEmpty(year);
                }
            }
            return deleted;
        } catch (IOException e) {
            throw new StorageException("Storage " + name + ": retention failed (" + deleted
                    + " files deleted before the error): " + e, e);
        }
    }

    @Override
    public boolean isReachable() {
        return Files.isDirectory(root) && Files.isWritable(root);
    }

    Path root() {
        return root;
    }

    private void requireRoot() throws StorageException {
        if (!isReachable()) {
            throw new StorageException("Storage " + name + ": " + root + " is missing or not writable");
        }
    }

    private Path resolve(String remoteKey) throws StorageException {
        Path target = root.resolve(remoteKey).normalize();
        if (!target.startsWith(root) || target.equals(root)) {
            throw new StorageException("Storage " + name + ": invalid key " + remoteKey);
        }
        return target;
    }

    private static List<Path> subDirs(Path dir, Pattern namePattern) throws IOException {
        List<Path> dirs = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path p : entries) {
                if (namePattern.matcher(p.getFileName().toString()).matches()
                        && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    dirs.add(p);
                }
            }
        }
        dirs.sort(Comparator.naturalOrder());
        return dirs;
    }

    private static int deleteRecursively(Path dir) throws IOException {
        int count = 0;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    count++;
                }
                Files.deleteIfExists(p);
            }
        }
        return count;
    }

    private void removeIfEmpty(Path dir) {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            if (!entries.iterator().hasNext()) {
                Files.deleteIfExists(dir);
            }
        } catch (IOException e) {
            // a segment may have been written meanwhile: keep the directory
            log.debug("Storage {}: could not remove empty directory {}: {}", name, dir, e.getMessage());
        }
    }

    private void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {
            log.debug("Storage {}: could not delete {}: {}", name, p, e.getMessage());
        }
    }
}

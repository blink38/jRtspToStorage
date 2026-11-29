package org.jrtsptostorage.storage;

import java.nio.file.Path;
import java.time.LocalDate;

public interface VideoStorage extends AutoCloseable {

    String name();

    /** Atomic upload: the file is visible under remoteKey only once complete. */
    void upload(Path localFile, String remoteKey) throws StorageException;

    /**
     * Deletes everything whose date (derived from the path) is strictly before cutoff. Returns the number of
     * deleted items.
     */
    int deleteOlderThan(LocalDate cutoff) throws StorageException;

    /** Lightweight availability check. */
    boolean isReachable();

    /** Releases connections. */
    @Override
    default void close() {
    }
}

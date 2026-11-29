package org.jrtsptostorage.storage;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/**
 * Storage able to receive the segment being recorded, byte by byte, as {@code <remoteKey>.live}.
 * All {@code remoteKey} arguments are the final segment key (without the {@code .live} suffix).
 */
public interface LiveCapableStorage extends VideoStorage {

    String LIVE_SUFFIX = ".live";

    /** False when live streaming is disabled for this storage in the configuration. */
    boolean liveStreamingEnabled();

    /** Writes {@code length} bytes of {@code data} at {@code offset} in {@code <remoteKey>.live} (created if needed). */
    void writeLive(String remoteKey, long offset, byte[] data, int length) throws StorageException;

    /** Deletes {@code <remoteKey>.live} if present. */
    void deleteLive(String remoteKey) throws StorageException;

    /** True if the final segment {@code remoteKey} exists. */
    boolean exists(String remoteKey) throws StorageException;

    /**
     * Lists {@code .live} files last modified before {@code olderThan}. Returned keys are final segment keys
     * (the {@code .live} suffix removed).
     */
    List<RemoteFile> listLive(Instant olderThan) throws StorageException;

    /** Downloads {@code <remoteKey>.live} to {@code localFile}. */
    void downloadLive(String remoteKey, Path localFile) throws StorageException;
}

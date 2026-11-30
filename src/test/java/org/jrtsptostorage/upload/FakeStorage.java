package org.jrtsptostorage.upload;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.jrtsptostorage.storage.LiveCapableStorage;
import org.jrtsptostorage.storage.RemoteFile;
import org.jrtsptostorage.storage.StorageException;

/** In-memory live-capable storage with scriptable upload and live-write behaviour. */
class FakeStorage implements LiveCapableStorage {

    @FunctionalInterface
    interface UploadAction {
        void upload(Path file, String key, int attempt) throws StorageException;
    }

    @FunctionalInterface
    interface LiveAction {
        void write(String key, long offset, int length, int call) throws StorageException;
    }

    record Upload(Path file, String key, long nanoTime) {
    }

    private final String name;
    private final boolean live;
    final List<Upload> uploads = new CopyOnWriteArrayList<>();
    final List<String> deletedLive = new CopyOnWriteArrayList<>();
    final List<String> events = new CopyOnWriteArrayList<>();
    final Map<String, byte[]> files = new ConcurrentHashMap<>();
    final Map<String, java.io.ByteArrayOutputStream> liveFiles = new ConcurrentHashMap<>();
    final List<Long> liveOffsets = new CopyOnWriteArrayList<>();
    final AtomicInteger liveCalls = new AtomicInteger();
    volatile UploadAction onUpload = (file, key, attempt) -> { };
    volatile LiveAction onLive = (key, offset, length, call) -> { };
    volatile StorageException deleteLiveFailure;

    FakeStorage(String name, boolean live) {
        this.name = name;
        this.live = live;
    }

    int uploadsOf(String key) {
        return (int) uploads.stream().filter(u -> u.key().equals(key)).count();
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public void upload(Path localFile, String remoteKey) throws StorageException {
        int attempt = uploadsOf(remoteKey) + 1;
        uploads.add(new Upload(localFile, remoteKey, System.nanoTime()));
        events.add("upload " + remoteKey);
        onUpload.upload(localFile, remoteKey, attempt);
        try {
            files.put(remoteKey, Files.readAllBytes(localFile));
        } catch (java.io.IOException e) {
            throw new StorageException("read failed", e);
        }
    }

    @Override
    public int deleteOlderThan(LocalDate cutoff) {
        return 0;
    }

    @Override
    public boolean isReachable() {
        return true;
    }

    @Override
    public boolean liveStreamingEnabled() {
        return live;
    }

    @Override
    public void writeLive(String remoteKey, long offset, byte[] data, int length) throws StorageException {
        int call = liveCalls.incrementAndGet();
        onLive.write(remoteKey, offset, length, call);
        java.io.ByteArrayOutputStream out = liveFiles.computeIfAbsent(remoteKey, k -> new java.io.ByteArrayOutputStream());
        if (offset != out.size()) {
            throw new IllegalStateException("non-contiguous write at " + offset + ", remote size " + out.size());
        }
        liveOffsets.add(offset);
        out.write(data, 0, length);
    }

    @Override
    public void deleteLive(String remoteKey) throws StorageException {
        events.add("deleteLive " + remoteKey);
        if (deleteLiveFailure != null) {
            throw deleteLiveFailure;
        }
        deletedLive.add(remoteKey);
    }

    @Override
    public boolean exists(String remoteKey) {
        return files.containsKey(remoteKey);
    }

    @Override
    public List<RemoteFile> listLive(Instant olderThan) {
        return List.of();
    }

    @Override
    public void downloadLive(String remoteKey, Path localFile) {
        throw new UnsupportedOperationException();
    }
}

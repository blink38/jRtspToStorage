package org.jrtsptostorage.upload;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.jrtsptostorage.config.CameraProperties;
import org.jrtsptostorage.config.LifecyclePhases;
import org.jrtsptostorage.config.UploadProperties;
import org.jrtsptostorage.recording.RecordingStatus;
import org.jrtsptostorage.storage.LiveCapableStorage;
import org.jrtsptostorage.storage.RemotePathResolver;
import org.jrtsptostorage.storage.StorageException;
import org.jrtsptostorage.storage.StorageRegistry;
import org.jrtsptostorage.util.RtspUrls;
import org.jrtsptostorage.util.SegmentName;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import lombok.extern.log4j.Log4j2;

/**
 * Streams the segment being recorded to live-capable (SSH) storages as {@code <remoteKey>.live} (spec §2 #12).
 *
 * <p>Every {@code upload.live.flush-interval}, for each camera having live-capable storages, the bytes appended
 * to the active segment since the last confirmed remote offset are sent with
 * {@link LiveCapableStorage#writeLive}, in chunks of at most {@link #CHUNK_SIZE} bytes (one reusable buffer: the
 * Pi heap is small). Failures are logged (WARN at most every {@link #WARN_INTERVAL} per storage, DEBUG otherwise)
 * and retried on the next tick from the last confirmed offset. This runs on its own thread and never blocks
 * recording.
 *
 * <p>The {@code .live} copy is append-only and therefore <b>not indexed</b>: when a segment ends, ffmpeg rewrites
 * the Matroska header (seek head, cues, duration) at the start of the local file, and that rewrite is not
 * propagated. This is accepted: once the segment is finished, {@link UploadService} uploads the final indexed file
 * and deletes the {@code .live}; if the daemon dies before that, {@code LiveSegmentRecovery} remuxes the orphan
 * {@code .live} into a playable file. When the active segment changes, the state of the previous one is simply
 * forgotten. A late write after the final upload may leave a {@code .live} behind; recovery deletes such
 * leftovers.
 */
@Log4j2
@Component
public class LiveSshStreamer implements SmartLifecycle {

    static final int CHUNK_SIZE = 512 * 1024;
    static final Duration WARN_INTERVAL = Duration.ofMinutes(5);

    private final CameraProperties cameras;
    private final StorageRegistry registry;
    private final RecordingStatus recordingStatus;
    private final Clock clock;
    private final Duration flushInterval;

    /** Only touched by the streamer thread. */
    private final Map<String, LiveState> states = new HashMap<>();
    private final Map<String, Instant> lastWarn = new ConcurrentHashMap<>();
    private final byte[] chunk = new byte[CHUNK_SIZE];

    private ScheduledExecutorService scheduler;
    private volatile boolean running;

    public LiveSshStreamer(CameraProperties cameras, StorageRegistry registry, RecordingStatus recordingStatus,
            UploadProperties upload, Clock clock) {
        this.cameras = cameras;
        this.registry = registry;
        this.recordingStatus = recordingStatus;
        this.clock = clock;
        this.flushInterval = upload.live().flushInterval();
    }

    /** One pass over every camera; called periodically by the internal scheduler. */
    void flush() {
        for (String camera : cameras.flux().keySet()) {
            if (!running) {
                return;
            }
            try {
                flushCamera(camera);
            } catch (RuntimeException e) {
                log.warn("Live streaming of camera {} failed: {}", camera, RtspUrls.mask(e.getMessage()));
            }
        }
    }

    private void flushCamera(String camera) {
        List<LiveCapableStorage> storages = registry.liveStoragesForCamera(camera);
        if (storages.isEmpty()) {
            return;
        }
        Optional<Path> active = recordingStatus.activeSegment(camera);
        Optional<SegmentName> name = active.flatMap(SegmentName::parse);
        if (name.isEmpty()) {
            states.remove(camera);
            return;
        }
        LiveState state = states.get(camera);
        if (state == null || !state.segment().equals(name.get())) {
            state = new LiveState(name.get(), RemotePathResolver.remoteKey(name.get()), new HashMap<>());
            states.put(camera, state);
        }
        Path file = active.get();
        long size;
        try {
            size = Files.size(file);
        } catch (IOException e) {
            return; // segment just finished or moved: nothing to stream
        }
        for (LiveCapableStorage storage : storages) {
            if (!running) {
                return;
            }
            stream(file, size, state, storage);
        }
    }

    private void stream(Path file, long size, LiveState state, LiveCapableStorage storage) {
        long offset = state.offsets().getOrDefault(storage.name(), 0L);
        if (offset >= size) {
            return;
        }
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            while (offset < size && running) {
                int length = read(channel, offset, (int) Math.min(chunk.length, size - offset));
                if (length <= 0) {
                    break;
                }
                storage.writeLive(state.remoteKey(), offset, chunk, length);
                offset += length;
                state.offsets().put(storage.name(), offset);
            }
            lastWarn.remove(storage.name());
        } catch (NoSuchFileException e) {
            // finished segment moved away; the final upload takes over
        } catch (IOException | StorageException | RuntimeException e) {
            reportFailure(storage.name(), state, e);
        }
    }

    private int read(FileChannel channel, long position, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(chunk, 0, length);
        int total = 0;
        while (buffer.hasRemaining()) {
            int n = channel.read(buffer, position + total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    private void reportFailure(String storage, LiveState state, Exception e) {
        Instant now = clock.instant();
        Instant last = lastWarn.get(storage);
        String message = "Live write of {} to {} failed at offset {}, retrying next tick: {}";
        String error = RtspUrls.mask(e.getMessage());
        long offset = state.offsets().getOrDefault(storage, 0L);
        if (last == null || Duration.between(last, now).compareTo(WARN_INTERVAL) >= 0) {
            lastWarn.put(storage, now);
            log.warn(message, state.segment(), storage, offset, error);
        } else {
            log.debug(message, state.segment(), storage, offset, error);
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("live-streamer").factory());
        executor.scheduleWithFixedDelay(this::flush, flushInterval.toMillis(), flushInterval.toMillis(),
                TimeUnit.MILLISECONDS);
        scheduler = executor;
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (scheduler == null) {
            return;
        }
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            scheduler.shutdownNow();
        }
        scheduler = null;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return LifecyclePhases.UPLOAD;
    }

    /** Remote offsets of the active segment of one camera, per storage name. */
    private record LiveState(SegmentName segment, String remoteKey, Map<String, Long> offsets) {
    }
}

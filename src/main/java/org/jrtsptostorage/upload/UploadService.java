package org.jrtsptostorage.upload;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.jrtsptostorage.config.BackoffProperties;
import org.jrtsptostorage.config.LifecyclePhases;
import org.jrtsptostorage.config.UploadProperties;
import org.jrtsptostorage.spool.CompletedSegmentSink;
import org.jrtsptostorage.spool.Segment;
import org.jrtsptostorage.spool.UploadStateStore;
import org.jrtsptostorage.storage.LiveCapableStorage;
import org.jrtsptostorage.storage.RemotePathResolver;
import org.jrtsptostorage.storage.StorageException;
import org.jrtsptostorage.storage.StorageRegistry;
import org.jrtsptostorage.storage.VideoStorage;
import org.jrtsptostorage.util.RtspUrls;
import org.jrtsptostorage.util.SegmentName;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import lombok.extern.log4j.Log4j2;

/**
 * Uploads finished segments to every storage of their camera (spec §7).
 *
 * <p>Concurrency: each (segment, storage) pair is an independent job run by a fixed pool of
 * {@code upload.parallelism} virtual threads fed by an unbounded FIFO queue. A failed job is re-queued by a single
 * scheduler thread after an exponential backoff ({@code upload.retry-backoff}); no thread sleeps while waiting, and
 * a failing storage never blocks the other storages or segments.
 *
 * <p>The local file is always resolved through {@link UploadStateStore#locate} right before the upload, because
 * BufferManager may move it from the RAM buffer to the disk spool at any time. When every storage of the camera
 * has confirmed, the local file and its markers are deleted.
 *
 * <p>Shutdown ({@link #stop()}): new submissions are refused, delayed retries towards storages considered
 * reachable are run immediately, then queued and running uploads get {@link #DRAIN_TIMEOUT} to finish before the
 * workers are interrupted. Files are never moved here: BufferManager (stopped after this service) evacuates the
 * RAM buffer; whatever is left is resubmitted by the scanner on the next start.
 */
@Log4j2
@Component
public class UploadService implements CompletedSegmentSink, SmartLifecycle {

    /** Total time given to uploads on shutdown (systemd TimeoutStopSec is 60 s and recording stops first). */
    static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(30);

    private final BackoffProperties backoff;
    private final StorageRegistry registry;
    private final UploadStateStore store;
    private final Clock clock;
    private final StorageReachabilityTracker reachability;
    private final Duration drainTimeout;

    private final ExecutorService workers;
    private final ScheduledExecutorService retryScheduler;

    /** Segments with at least one queued/running/delayed job, mapped to the storages still pending. */
    private final Map<SegmentName, Set<String>> inProgress = new ConcurrentHashMap<>();
    /** Jobs waiting for their retry delay. */
    private final Set<Job> delayedRetries = ConcurrentHashMap.newKeySet();

    private volatile boolean accepting = true;
    private volatile boolean running;

    @org.springframework.beans.factory.annotation.Autowired
    public UploadService(UploadProperties properties, StorageRegistry registry, UploadStateStore store,
            ApplicationEventPublisher publisher, Clock clock) {
        this(properties, registry, store, publisher, clock, DRAIN_TIMEOUT);
    }

    UploadService(UploadProperties properties, StorageRegistry registry, UploadStateStore store,
            ApplicationEventPublisher publisher, Clock clock, Duration drainTimeout) {
        this.backoff = properties.retryBackoff().toBackoff();
        this.registry = registry;
        this.store = store;
        this.clock = clock;
        this.reachability = new StorageReachabilityTracker(publisher, clock);
        this.drainTimeout = drainTimeout;
        int parallelism = properties.parallelism();
        this.workers = new ThreadPoolExecutor(parallelism, parallelism, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), Thread.ofPlatform().daemon().name("upload-", 0).factory());
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("upload-retry").factory());
        scheduler.setRemoveOnCancelPolicy(true);
        this.retryScheduler = scheduler;
    }

    // ------------------------------------------------------------------ submission

    /** Idempotent: a segment already queued or in progress is ignored. */
    @Override
    public void submit(Segment segment) {
        SegmentName name = segment.name();
        if (!accepting) {
            log.debug("Upload service stopping, segment {} not accepted", name);
            return;
        }
        if (inProgress.containsKey(name)) {
            return;
        }
        List<VideoStorage> storages = registry.forCamera(name.camera());
        if (storages.isEmpty()) {
            log.warn("No storage configured for camera {}: segment {} kept locally", name.camera(), name);
            return;
        }
        Set<String> pending = new LinkedHashSet<>();
        try {
            for (VideoStorage storage : storages) {
                if (!store.isUploaded(name, storage.name())) {
                    pending.add(storage.name());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Cannot read upload state of {}: {}", name, e.getMessage());
            return;
        }
        if (pending.isEmpty()) {
            deleteIfComplete(name);
            return;
        }
        Set<String> tracked = ConcurrentHashMap.newKeySet();
        tracked.addAll(pending);
        if (inProgress.putIfAbsent(name, tracked) != null) {
            return;
        }
        log.debug("Segment {} queued for {}", name, pending);
        for (String storage : pending) {
            dispatch(new Job(name, registry.get(storage), 0));
        }
    }

    /** Number of segments currently queued, uploading or waiting for a retry. */
    public int pendingSegments() {
        return inProgress.size();
    }

    // ------------------------------------------------------------------ job execution

    private void dispatch(Job job) {
        try {
            workers.execute(() -> runSafely(job));
        } catch (RejectedExecutionException e) {
            log.debug("Upload of {} to {} not run (shutting down)", job.name(), job.storage().name());
            finish(job);
        }
    }

    private void runSafely(Job job) {
        try {
            run(job);
        } catch (RuntimeException e) {
            onFailure(job, e);
        }
    }

    private void run(Job job) {
        SegmentName name = job.name();
        VideoStorage storage = job.storage();
        if (store.isUploaded(name, storage.name())) {
            finish(job);
            return;
        }
        Optional<Path> located = store.locate(name);
        if (located.isEmpty()) {
            log.info("Segment {} no longer exists locally, upload to {} dropped", name, storage.name());
            finish(job);
            return;
        }
        Path file = located.get();
        String remoteKey = RemotePathResolver.remoteKey(name);
        long size = sizeOf(file);
        Instant start = clock.instant();
        try {
            storage.upload(file, remoteKey);
        } catch (StorageException | RuntimeException e) {
            if (retryAfterMove(job, file)) {
                return;
            }
            onFailure(job, e);
            return;
        }
        Duration took = Duration.between(start, clock.instant());
        store.markUploaded(name, storage.name());
        reachability.success(storage.name());
        log.info("Segment {} uploaded to {} ({} bytes in {} ms)", name, storage.name(), size, took.toMillis());
        deleteLiveCopy(storage, remoteKey);
        finish(job);
    }

    /**
     * If the upload failed because the file was moved (buffer → spool) or deleted meanwhile, retries at once
     * (or drops the job) instead of counting it as a storage failure.
     */
    private boolean retryAfterMove(Job job, Path triedFile) {
        Optional<Path> now;
        try {
            now = store.locate(job.name());
        } catch (RuntimeException e) {
            return false;
        }
        if (now.isEmpty()) {
            log.info("Segment {} disappeared during upload to {}, job dropped", job.name(), job.storage().name());
            finish(job);
            return true;
        }
        if (!now.get().equals(triedFile) && accepting) {
            log.debug("Segment {} moved during upload to {}, retrying from {}", job.name(), job.storage().name(),
                    now.get());
            dispatch(job);
            return true;
        }
        return false;
    }

    private void deleteLiveCopy(VideoStorage storage, String remoteKey) {
        if (storage instanceof LiveCapableStorage live && live.liveStreamingEnabled()) {
            try {
                live.deleteLive(remoteKey);
            } catch (StorageException | RuntimeException e) {
                log.warn("Could not delete {}{} on {}: {}", remoteKey, LiveCapableStorage.LIVE_SUFFIX,
                        storage.name(), RtspUrls.mask(e.getMessage()));
            }
        }
    }

    private void onFailure(Job job, Exception e) {
        String storage = job.storage().name();
        String error = RtspUrls.mask(describe(e));
        reachability.failure(storage, error);
        int attempt = job.attempt() + 1;
        if (!accepting) {
            log.warn("Upload of {} to {} failed during shutdown, left for next start: {}", job.name(), storage, error);
            finish(job);
            return;
        }
        Duration delay = RetryBackoff.delay(backoff, attempt);
        log.warn("Upload of {} to {} failed (attempt {}), retry in {} s: {}", job.name(), storage, attempt,
                delay.toSeconds(), error);
        Job retry = new Job(job.name(), job.storage(), attempt);
        delayedRetries.add(retry);
        try {
            retryScheduler.schedule(() -> {
                if (delayedRetries.remove(retry)) {
                    dispatch(retry);
                }
            }, delay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException rejected) {
            delayedRetries.remove(retry);
            finish(job);
        }
    }

    /** Marks the job's storage as done for its segment; deletes the local file once no job remains. */
    private void finish(Job job) {
        Set<String> pending = inProgress.get(job.name());
        if (pending == null) {
            return;
        }
        pending.remove(job.storage().name());
        if (pending.isEmpty() && inProgress.remove(job.name(), pending)) {
            deleteIfComplete(job.name());
        }
    }

    private void deleteIfComplete(SegmentName name) {
        Set<String> storages = registry.forCamera(name.camera()).stream()
                .map(VideoStorage::name)
                .collect(Collectors.toSet());
        try {
            if (!storages.isEmpty() && store.isFullyUploaded(name, storages)) {
                long freed = store.delete(name);
                log.debug("Segment {} sent to every storage, deleted locally ({} bytes)", name, freed);
            }
        } catch (RuntimeException e) {
            log.warn("Could not delete local segment {}: {}", name, e.getMessage());
        }
    }

    private static long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return -1;
        }
    }

    private static String describe(Throwable e) {
        String message = e.getMessage();
        Throwable cause = e.getCause();
        if (cause != null && cause.getMessage() != null && !cause.getMessage().equals(message)) {
            message = (message == null ? "" : message + ": ") + cause.getMessage();
        }
        return message != null ? message : e.getClass().getSimpleName();
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        accepting = false;
        retryScheduler.shutdownNow();
        // Delayed retries towards storages that currently work get one last chance during the drain.
        for (Job job : Set.copyOf(delayedRetries)) {
            if (delayedRetries.remove(job)) {
                if (reachability.isReachable(job.storage().name())) {
                    dispatch(job);
                } else {
                    finish(job);
                }
            }
        }
        workers.shutdown();
        int pending = inProgress.size();
        if (pending > 0) {
            log.info("Waiting up to {} s for {} segment(s) being uploaded", drainTimeout.toSeconds(), pending);
        }
        try {
            if (!workers.awaitTermination(drainTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("Uploads still running after {} s, interrupting; {} segment(s) left for next start",
                        drainTimeout.toSeconds(), inProgress.size());
                workers.shutdownNow();
                workers.awaitTermination(2, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            workers.shutdownNow();
        }
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return LifecyclePhases.UPLOAD;
    }

    /** One upload of one segment to one storage; {@code attempt} counts previous failures. */
    record Job(SegmentName name, VideoStorage storage, int attempt) {
    }
}

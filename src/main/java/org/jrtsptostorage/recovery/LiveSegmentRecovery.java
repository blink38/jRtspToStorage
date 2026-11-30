package org.jrtsptostorage.recovery;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

import org.jrtsptostorage.config.RecoveryProperties;
import org.jrtsptostorage.config.SpoolProperties;
import org.jrtsptostorage.spool.UploadStateStore;
import org.jrtsptostorage.storage.LiveCapableStorage;
import org.jrtsptostorage.storage.RemoteFile;
import org.jrtsptostorage.storage.StorageException;
import org.jrtsptostorage.storage.StorageRegistry;
import org.jrtsptostorage.storage.VideoStorage;
import org.jrtsptostorage.util.RtspUrls;
import org.jrtsptostorage.util.SegmentName;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.extern.log4j.Log4j2;

/**
 * Repairs orphan remote {@code .live} files left by an interrupted run (power cut, crash): each one older than
 * {@code recovery.live-segments.min-age} is downloaded to {@code <spool>/.recovery/}, remuxed by ffmpeg into an
 * indexed Matroska file, uploaded under the final key <b>on the same storage only</b>, then deleted remotely.
 * A {@code .live} whose final file already exists is a leftover (late live write after the final upload) and is
 * simply deleted. A {@code .live} whose segment still exists locally is skipped: {@code UploadService} will send
 * the real final file and delete it. Failures are logged and the {@code .live} is kept for the next run. Runs never
 * overlap.
 */
@Log4j2
@Component
public class LiveSegmentRecovery {

    static final String RECOVERY_DIR = ".recovery";

    private final RecoveryProperties.LiveSegments properties;
    private final StorageRegistry registry;
    private final UploadStateStore stateStore;
    private final FfmpegRemuxer remuxer;
    private final Clock clock;
    private final Path workDir;
    private final ReentrantLock runLock = new ReentrantLock();

    public LiveSegmentRecovery(RecoveryProperties recovery, SpoolProperties spool, StorageRegistry registry,
            UploadStateStore stateStore, FfmpegRemuxer remuxer, Clock clock) {
        this.properties = recovery.liveSegments();
        this.registry = registry;
        this.stateStore = stateStore;
        this.remuxer = remuxer;
        this.clock = clock;
        this.workDir = spool.directory().resolve(RECOVERY_DIR);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (properties.enabled() && properties.onStartup()) {
            Thread.ofPlatform().daemon().name("live-recovery-startup").start(this::runSafely);
        }
    }

    @Scheduled(cron = "${recovery.live-segments.cron}")
    public void scheduledRun() {
        if (properties.enabled()) {
            runSafely();
        }
    }

    private void runSafely() {
        try {
            run();
        } catch (RuntimeException e) {
            log.warn("Live segment recovery failed: {}", RtspUrls.mask(e.getMessage()));
        }
    }

    /**
     * One recovery pass over every live-capable storage. Returns the number of {@code .live} files repaired, or
     * -1 if another pass is already running.
     */
    public int run() {
        if (!runLock.tryLock()) {
            log.debug("Live segment recovery already running, skipped");
            return -1;
        }
        try {
            int repaired = 0;
            Instant olderThan = clock.instant().minus(properties.minAge());
            for (VideoStorage storage : registry.all()) {
                if (storage instanceof LiveCapableStorage live && live.liveStreamingEnabled()) {
                    repaired += recoverStorage(live, olderThan);
                }
            }
            return repaired;
        } finally {
            runLock.unlock();
        }
    }

    private int recoverStorage(LiveCapableStorage storage, Instant olderThan) {
        List<RemoteFile> orphans;
        try {
            orphans = storage.listLive(olderThan);
        } catch (StorageException | RuntimeException e) {
            log.warn("Cannot list .live files on {}: {}", storage.name(), RtspUrls.mask(e.getMessage()));
            return 0;
        }
        if (orphans.isEmpty()) {
            return 0;
        }
        log.info("{} orphan .live file(s) found on {}", orphans.size(), storage.name());
        int repaired = 0;
        for (RemoteFile orphan : orphans) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            if (recover(storage, orphan.key())) {
                repaired++;
            }
        }
        return repaired;
    }

    /** Returns true if the {@code .live} was repaired into a final segment. */
    private boolean recover(LiveCapableStorage storage, String finalKey) {
        String fileName = finalKey.substring(finalKey.lastIndexOf('/') + 1);
        try {
            if (storage.exists(finalKey)) {
                storage.deleteLive(finalKey);
                log.info("Leftover {}{} deleted on {} (final segment present)", finalKey,
                        LiveCapableStorage.LIVE_SUFFIX, storage.name());
                return false;
            }
            var name = SegmentName.parse(fileName);
            if (name.isPresent() && stateStore.locate(name.get()).isPresent()
                    && !stateStore.isUploaded(name.get(), storage.name())) {
                log.debug("{} still pending locally, left to the upload service", fileName);
                return false;
            }
            repair(storage, finalKey, fileName);
            return true;
        } catch (StorageException | IOException | RuntimeException e) {
            log.warn("Recovery of {}{} on {} failed, kept for next run: {}", finalKey,
                    LiveCapableStorage.LIVE_SUFFIX, storage.name(), RtspUrls.mask(e.getMessage()));
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void repair(LiveCapableStorage storage, String finalKey, String fileName)
            throws StorageException, IOException, InterruptedException {
        Files.createDirectories(workDir);
        cleanWorkDir(fileName);
        Path downloaded = workDir.resolve(fileName + LiveCapableStorage.LIVE_SUFFIX);
        Path remuxed = workDir.resolve(fileName + ".recovered");
        try {
            storage.downloadLive(finalKey, downloaded);
            remuxer.remux(downloaded, remuxed);
            storage.upload(remuxed, finalKey);
            storage.deleteLive(finalKey);
            log.info("Orphan {}{} on {} repaired into {} ({} bytes)", finalKey, LiveCapableStorage.LIVE_SUFFIX,
                    storage.name(), finalKey, Files.size(remuxed));
        } finally {
            Files.deleteIfExists(downloaded);
            Files.deleteIfExists(remuxed);
        }
    }

    /** Removes temp files of an earlier interrupted run for the same segment. */
    private void cleanWorkDir(String fileName) {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(workDir, fileName + ".*")) {
            for (Path f : files) {
                Files.deleteIfExists(f);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

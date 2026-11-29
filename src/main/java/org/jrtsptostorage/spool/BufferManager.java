package org.jrtsptostorage.spool;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.jrtsptostorage.config.BufferProperties;
import org.jrtsptostorage.config.CameraProperties;
import org.jrtsptostorage.config.CameraProperties.CameraConfig;
import org.jrtsptostorage.config.LifecyclePhases;
import org.jrtsptostorage.config.SpoolProperties;
import org.jrtsptostorage.event.SegmentsDroppedEvent;
import org.jrtsptostorage.event.SpoolUsageEvent;
import org.jrtsptostorage.recording.OutputDirectoryProvider;
import org.jrtsptostorage.recording.RecordingStatus;
import org.jrtsptostorage.spool.SegmentFiles.LocalSegment;
import org.jrtsptostorage.util.SegmentName;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * RAM buffer (tmpfs) management (spec §2 #11, §6, §7). Every {@code spool.scan-interval}:
 * <ol>
 *   <li>finished buffer segments not uploaded to all their storages after {@code buffer.max-wait} go to the disk
 *       spool;</li>
 *   <li>above {@code fallback-threshold}, the oldest finished buffer segments go to the disk spool;</li>
 *   <li>above {@code emergency-threshold} (or on ENOSPC) ffmpeg writes directly to the disk spool, until the buffer
 *       drops below {@code recovery-threshold};</li>
 *   <li>above {@code spool.max-size}, the oldest unsent spool segments are deleted ({@link SegmentsDroppedEvent});
 *       a {@link SpoolUsageEvent} is published.</li>
 * </ol>
 * Stopped last ({@link LifecyclePhases#BUFFER}, after the upload drain): moves every segment left in the RAM
 * buffer to the disk spool, since tmpfs does not survive a reboot.
 */
@Log4j2
@Component
@RequiredArgsConstructor
public class BufferManager implements SmartLifecycle, OutputDirectoryProvider {

    private final BufferProperties buffer;
    private final SpoolProperties spool;
    private final CameraProperties cameras;
    private final UploadStateStore store;
    /** Lazy: RecordingManager depends on this bean (OutputDirectoryProvider). */
    private final ObjectProvider<RecordingStatus> recordingStatus;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    private volatile boolean emergency;
    private volatile boolean running;
    private ScheduledExecutorService scheduler;

    // ------------------------------------------------------------------ OutputDirectoryProvider

    @Override
    public Path outputDirectory(String camera) {
        return emergency ? store.spoolDirectory(camera) : store.bufferDirectory(camera);
    }

    @Override
    public void reportNoSpace(String camera) {
        if (emergency) {
            log.warn("Camera {}: no space left on device while already writing to the disk spool", camera);
        } else {
            setEmergency(true, "ffmpeg reported \"No space left on device\" for camera " + camera);
        }
    }

    public boolean isEmergency() {
        return emergency;
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        for (Path dir : List.of(buffer.directory(), spool.directory())) {
            try {
                Files.createDirectories(dir);
            } catch (IOException e) {
                log.warn("Cannot create directory {}: {}", dir, e.toString());
            }
        }
        long interval = spool.scanInterval().toMillis();
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("buffer-manager").factory());
        scheduler.scheduleWithFixedDelay(this::safeCycle, interval, interval, TimeUnit.MILLISECONDS);
        running = true;
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(30, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        evacuateBuffer();
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return LifecyclePhases.BUFFER;
    }

    // ------------------------------------------------------------------ periodic cycle

    private void safeCycle() {
        try {
            cycle();
        } catch (RuntimeException e) {
            log.error("Buffer management cycle failed: {}", e.toString());
        }
    }

    /** One management pass (package-private for tests). */
    synchronized void cycle() {
        long max = buffer.maxSize().toBytes();
        long used = SegmentFiles.totalSize(buffer.directory());
        Instant now = clock.instant();

        List<LocalSegment> finished = finishedBufferSegments();
        Set<SegmentName> moved = new HashSet<>();

        // 1. max-wait: not uploaded everywhere after buffer.max-wait
        for (LocalSegment s : finished) {
            Duration age = Duration.between(s.lastModified(), now);
            if (age.compareTo(buffer.maxWait()) > 0 && !isFullyUploaded(s.name()) && moveToSpool(s)) {
                moved.add(s.name());
                used -= s.size();
            }
        }

        // 2. fallback threshold: oldest finished segments first
        long fallback = percent(max, buffer.fallbackThreshold());
        if (used > fallback) {
            for (LocalSegment s : finished) {
                if (used <= fallback) {
                    break;
                }
                if (!moved.contains(s.name()) && moveToSpool(s)) {
                    moved.add(s.name());
                    used -= s.size();
                }
            }
        }

        // 3. emergency mode
        updateMode(used, max);

        // 4. disk spool size
        enforceSpoolLimit(now);
    }

    void updateMode(long used, long max) {
        int pct = max <= 0 ? 0 : (int) (used * 100 / max);
        if (!emergency && used > percent(max, buffer.emergencyThreshold())) {
            setEmergency(true, "RAM buffer at " + pct + "% (> " + buffer.emergencyThreshold() + "%)");
        } else if (emergency && used < percent(max, buffer.recoveryThreshold())) {
            setEmergency(false, "RAM buffer back to " + pct + "% (< " + buffer.recoveryThreshold() + "%)");
        }
    }

    private void enforceSpoolLimit(Instant now) {
        long spoolMax = spool.maxSize().toBytes();
        long spoolUsed = SegmentFiles.totalSize(spool.directory());
        if (spoolUsed > spoolMax) {
            List<LocalSegment> candidates = new ArrayList<>();
            for (String camera : cameras.flux().keySet()) {
                List<LocalSegment> all = allSegments(camera);
                boolean recording = isRecording(camera);
                SegmentFiles.list(store.spoolDirectory(camera), camera).stream()
                        .filter(s -> SegmentFiles.isFinished(s, all, recording))
                        .forEach(candidates::add);
            }
            candidates.sort(Comparator.comparing(s -> s.name().start()));
            List<String> dropped = new ArrayList<>();
            long freed = 0;
            for (LocalSegment s : candidates) {
                if (spoolUsed <= spoolMax) {
                    break;
                }
                try {
                    long f = store.delete(s.name());
                    freed += f;
                    spoolUsed -= f;
                    dropped.add(s.name().fileName());
                } catch (RuntimeException e) {
                    log.warn("Cannot delete spool segment {}: {}", s.name(), e.toString());
                }
            }
            if (!dropped.isEmpty()) {
                log.warn("Disk spool over {} MB: deleted {} oldest unsent segment(s) ({} MB): {}",
                        spoolMax / 1_048_576, dropped.size(), freed / 1_048_576, dropped);
                publish(new SegmentsDroppedEvent(List.copyOf(dropped), freed, now));
            }
        }
        publish(new SpoolUsageEvent(spoolUsed, spoolMax, now));
    }

    /** Finished segments still in the RAM buffer (all configured cameras), oldest first. */
    private List<LocalSegment> finishedBufferSegments() {
        List<LocalSegment> result = new ArrayList<>();
        for (String camera : cameras.flux().keySet()) {
            List<LocalSegment> all = allSegments(camera);
            boolean recording = isRecording(camera);
            SegmentFiles.list(store.bufferDirectory(camera), camera).stream()
                    .filter(s -> SegmentFiles.isFinished(s, all, recording))
                    .forEach(result::add);
        }
        result.sort(Comparator.comparing(s -> s.name().start()));
        return result;
    }

    private List<LocalSegment> allSegments(String camera) {
        return SegmentFiles.list(List.of(store.bufferDirectory(camera), store.spoolDirectory(camera)), camera);
    }

    /** Unknown recording state (bean unavailable) is treated as recording: the newest segment is kept. */
    private boolean isRecording(String camera) {
        RecordingStatus status = recordingStatus.getIfAvailable();
        return status == null || status.isRecording(camera);
    }

    /** A camera missing from the configuration is never considered fully uploaded (its data is kept on disk). */
    private boolean isFullyUploaded(SegmentName name) {
        CameraConfig config = cameras.flux().get(name.camera());
        if (config == null) {
            return false;
        }
        return store.isFullyUploaded(name, Set.copyOf(config.storages()));
    }

    private boolean moveToSpool(LocalSegment s) {
        try {
            return store.moveToSpool(s.name()).isPresent();
        } catch (RuntimeException e) {
            log.warn("Cannot move segment {} to the disk spool: {}", s.name(), e.toString());
            return false;
        }
    }

    // ------------------------------------------------------------------ shutdown evacuation

    /** Moves every segment of the RAM buffer (any camera directory) to the disk spool. */
    void evacuateBuffer() {
        Path root = buffer.directory();
        if (!Files.isDirectory(root)) {
            return;
        }
        int count = 0;
        try (DirectoryStream<Path> cameraDirs = Files.newDirectoryStream(root, Files::isDirectory)) {
            for (Path dir : cameraDirs) {
                String camera = dir.getFileName().toString();
                for (LocalSegment s : SegmentFiles.list(dir, camera)) {
                    if (moveToSpool(s)) {
                        count++;
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            log.error("Cannot evacuate the RAM buffer to the disk spool: {}", e.toString());
        }
        if (count > 0) {
            log.info("Moved {} segment(s) from the RAM buffer to the disk spool before shutdown", count);
        }
    }

    // ------------------------------------------------------------------ helpers

    private void setEmergency(boolean value, String reason) {
        emergency = value;
        if (value) {
            log.warn("Emergency mode ON: ffmpeg now writes to the disk spool {} ({})", spool.directory(), reason);
        } else {
            log.info("Emergency mode OFF: ffmpeg writes to the RAM buffer {} again ({})", buffer.directory(), reason);
        }
    }

    private void publish(Object event) {
        try {
            events.publishEvent(event);
        } catch (RuntimeException e) {
            log.warn("Event listener failed for {}: {}", event.getClass().getSimpleName(), e.toString());
        }
    }

    private static long percent(long max, int pct) {
        return max * pct / 100;
    }
}

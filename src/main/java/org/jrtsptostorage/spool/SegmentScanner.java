package org.jrtsptostorage.spool;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.log4j.Log4j2;
import org.jrtsptostorage.config.CameraProperties;
import org.jrtsptostorage.config.LifecyclePhases;
import org.jrtsptostorage.config.SpoolProperties;
import org.jrtsptostorage.recording.RecordingStatus;
import org.jrtsptostorage.spool.SegmentFiles.LocalSegment;
import org.jrtsptostorage.util.SegmentName;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Detects finished segments (spec §7) in {@code <buffer>/<camera>/} and {@code <spool>/<camera>/} every
 * {@code spool.scan-interval} and submits them to the {@link CompletedSegmentSink}. A segment is finished if a newer
 * one exists for the camera (in either directory) or no ffmpeg runs for it; at startup every file is finished.
 * Finished empty files are deleted. A segment is submitted once, and forgotten when its file disappears.
 *
 * <p>Phase {@code UPLOAD + 1}: starts after the upload service and stops before it, but after recording, so the
 * final scan in {@link #stop()} submits the segments finalised by the recording shutdown before uploads drain.
 */
@Log4j2
@Component
public class SegmentScanner implements SmartLifecycle {

    static final int PHASE = LifecyclePhases.SCANNER;

    private final CameraProperties cameras;
    private final SpoolProperties spool;
    private final UploadStateStore store;
    /**
     * Resolved lazily on purpose: a constructor dependency on RecordingManager would make Spring stop this scanner
     * BEFORE recording stops (dependents are stopped first), and the final scan would then miss the last segment.
     */
    private final Supplier<RecordingStatus> recordingStatus;
    private final CompletedSegmentSink sink;

    @Autowired
    public SegmentScanner(CameraProperties cameras, SpoolProperties spool, UploadStateStore store,
            ObjectProvider<RecordingStatus> recordingStatus, CompletedSegmentSink sink) {
        this(cameras, spool, store, (Supplier<RecordingStatus>) recordingStatus::getObject, sink);
    }

    SegmentScanner(CameraProperties cameras, SpoolProperties spool, UploadStateStore store,
            RecordingStatus recordingStatus, CompletedSegmentSink sink) {
        this(cameras, spool, store, () -> recordingStatus, sink);
    }

    private SegmentScanner(CameraProperties cameras, SpoolProperties spool, UploadStateStore store,
            Supplier<RecordingStatus> recordingStatus, CompletedSegmentSink sink) {
        this.cameras = cameras;
        this.spool = spool;
        this.store = store;
        this.recordingStatus = recordingStatus;
        this.sink = sink;
    }

    private final Set<SegmentName> submitted = ConcurrentHashMap.newKeySet();
    private volatile boolean running;
    private ScheduledExecutorService scheduler;

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        scan(true);
        long interval = spool.scanInterval().toMillis();
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("segment-scanner").factory());
        scheduler.scheduleWithFixedDelay(this::safeScan, interval, interval, TimeUnit.MILLISECONDS);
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
        safeScan(); // recording is stopped: submit the last finalised segments before the upload drain
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }

    private void safeScan() {
        try {
            scan(false);
        } catch (RuntimeException e) {
            log.error("Segment scan failed: {}", e.toString());
        }
    }

    /**
     * One scan (package-private for tests).
     *
     * @param startup true for the first scan after startup: every existing file is finished (crash recovery)
     */
    synchronized void scan(boolean startup) {
        Set<SegmentName> seen = new HashSet<>();
        for (String camera : cameras.flux().keySet()) {
            List<LocalSegment> all;
            try {
                all = SegmentFiles.list(List.of(store.bufferDirectory(camera), store.spoolDirectory(camera)), camera);
            } catch (RuntimeException e) {
                log.warn("Camera {}: cannot list segments: {}", camera, e.toString());
                continue;
            }
            boolean recording = !startup && recordingStatus.get().isRecording(camera);
            for (LocalSegment s : all) {
                seen.add(s.name());
                if (submitted.contains(s.name()) || !SegmentFiles.isFinished(s, all, recording)) {
                    continue;
                }
                if (s.size() == 0) {
                    deleteEmpty(s);
                    continue;
                }
                try {
                    sink.submit(new Segment(s.name(), s.path()));
                    submitted.add(s.name());
                    log.debug("Submitted finished segment {} ({} bytes)", s.name(), s.size());
                } catch (RuntimeException e) {
                    log.warn("Cannot submit segment {}: {}", s.name(), e.toString());
                }
            }
        }
        submitted.retainAll(seen);
    }

    private void deleteEmpty(LocalSegment s) {
        try {
            store.delete(s.name());
            log.info("Deleted empty segment {}", s.path());
        } catch (RuntimeException e) {
            log.warn("Cannot delete empty segment {}: {}", s.path(), e.toString());
        }
    }
}

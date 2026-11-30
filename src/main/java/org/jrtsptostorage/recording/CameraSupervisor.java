package org.jrtsptostorage.recording;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.log4j.Log4j2;
import org.jrtsptostorage.config.CameraProperties;
import org.jrtsptostorage.config.RecordingProperties;
import org.jrtsptostorage.event.CameraStateChangedEvent;
import org.jrtsptostorage.spool.SegmentFiles;
import org.jrtsptostorage.spool.SegmentFiles.LocalSegment;
import org.jrtsptostorage.util.RtspUrls;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Keeps one camera recording (spec §6): start ffmpeg → watch → restart with exponential backoff. Runs on its own
 * (virtual) thread via {@link #run()}; {@link #requestStop()} stops it gracefully.
 *
 * <p>Watchdog: a run is stalled when ffmpeg reports no progress (frames/size) or the newest segment file does not
 * grow for {@code stall-timeout}; it is then killed and restarted. States: {@link CameraState#RECORDING} once
 * progress is observed, {@link CameraState#RECONNECTING} when ffmpeg exited or stalled, {@link CameraState#OFFLINE}
 * after {@code camera-offline-after} continuously without recording. Each transition publishes a
 * {@link CameraStateChangedEvent}.
 *
 * <p>Output directory: polled from the {@link OutputDirectoryProvider}; on change, ffmpeg is restarted on the new
 * directory as soon as a new segment file appears (segment boundary), immediately on "No space left on device".
 */
@Log4j2
public class CameraSupervisor implements Runnable {

    static final int MIN_YEAR = 2024;
    static final Duration CLOCK_RETRY = Duration.ofSeconds(10);
    static final Duration GRACE_STOP_TIMEOUT = Duration.ofSeconds(10);
    static final Duration KILL_WAIT_TIMEOUT = Duration.ofSeconds(5);

    private final String camera;
    private final CameraProperties.Flux flux;
    private final RecordingProperties recording;
    private final Duration offlineAfter;
    private final StreamRecorder recorder;
    private final OutputDirectoryProvider outputs;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final Duration pollInterval;
    private final Backoff backoff;

    private final Object monitor = new Object();
    private volatile boolean stopping;
    private volatile RecordingHandle handle;
    private volatile Path currentDirectory;
    private volatile LocalDateTime runStart;

    private volatile CameraState state = CameraState.RECONNECTING;
    private volatile Instant notRecordingSince;
    private volatile Instant recordingSince;
    private volatile String lastError;

    // progress reported by the recorder (listener thread) for the current run
    private final Object progressLock = new Object();
    private long lastBytes;
    private long lastFrames;
    private long lastOutTime;
    private Instant lastProgressAt;
    private boolean progressSeen;
    private final RecorderListener progressListener = new RecorderListener() {
        @Override
        public void onProgress(long totalBytes, long frames) {
            CameraSupervisor.this.onProgress(totalBytes, frames, -1);
        }

        @Override
        public void onProgress(long totalBytes, long frames, long outTimeMicros) {
            CameraSupervisor.this.onProgress(totalBytes, frames, outTimeMicros);
        }
    };

    public CameraSupervisor(String camera, CameraProperties.Flux flux, RecordingProperties recording,
            Duration offlineAfter, StreamRecorder recorder, OutputDirectoryProvider outputs,
            ApplicationEventPublisher events, Clock clock, Duration pollInterval) {
        this.camera = camera;
        this.flux = flux;
        this.recording = recording;
        this.offlineAfter = offlineAfter;
        this.recorder = recorder;
        this.outputs = outputs;
        this.events = events;
        this.clock = clock;
        this.pollInterval = pollInterval;
        this.backoff = new Backoff(recording.restartBackoff().toBackoff());
        this.notRecordingSince = clock.instant();
    }

    public String camera() {
        return camera;
    }

    public CameraState state() {
        return state;
    }

    /** Masked last error, if any. */
    public Optional<String> lastError() {
        return Optional.ofNullable(lastError);
    }

    /** True while an ffmpeg process runs for this camera. */
    public boolean isRecording() {
        RecordingHandle h = handle;
        return h != null && !h.completion().isDone();
    }

    /** Newest segment file written by the current run in the current output directory. */
    public Optional<Path> activeSegment() {
        Path dir = currentDirectory;
        LocalDateTime since = runStart;
        if (!isRecording() || dir == null || since == null) {
            return Optional.empty();
        }
        return newestOfRun(dir, since).map(LocalSegment::path);
    }

    /** Asks the supervisor to stop: graceStop ffmpeg now; the supervisor thread kills it after 10 s if needed. */
    public void requestStop() {
        stopping = true;
        RecordingHandle h = handle;
        if (h != null) {
            h.graceStop();
        }
        synchronized (monitor) {
            monitor.notifyAll();
        }
    }

    @Override
    public void run() {
        log.info("Camera {}: supervisor started", camera);
        try {
            while (!stopping) {
                if (!clockIsSane()) {
                    waitFor(CLOCK_RETRY);
                    continue;
                }
                RunOutcome outcome = runOnce();
                if (!stopping) {
                    afterRun(outcome);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            RecordingHandle h = handle;
            if (h != null) {
                h.forceStop();
            }
        } catch (RuntimeException e) {
            log.error("Camera {}: supervisor crashed: {}", camera, RtspUrls.mask(e.toString()));
        } finally {
            log.info("Camera {}: recording stopped", camera);
        }
    }

    // ------------------------------------------------------------------ one ffmpeg run

    private RunOutcome runOnce() throws InterruptedException {
        Path dir = outputs.outputDirectory(camera);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            String msg = "cannot create output directory " + dir + ": " + e;
            return RunOutcome.failed(msg, FfmpegExitException.isNoSpaceLeft(msg));
        }
        resetProgress();
        currentDirectory = dir;
        runStart = LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
        RecordingRequest request = new RecordingRequest(camera, flux.url(), flux.user(), flux.password(), dir,
                recording.segmentDuration());
        RecordingHandle h;
        try {
            log.info("Camera {}: starting ffmpeg ({} -> {})", camera, RtspUrls.mask(flux.url()), dir);
            h = recorder.start(request, progressListener);
        } catch (RuntimeException e) {
            String msg = "ffmpeg could not be started: " + RtspUrls.mask(String.valueOf(e.getMessage()));
            return RunOutcome.failed(msg, FfmpegExitException.isNoSpaceLeft(msg));
        }
        handle = h;
        // requestStop() may have run between the stopping check and the handle assignment
        if (stopping) {
            h.graceStop();
        }
        try {
            RunOutcome outcome = supervise(h, dir);
            if (outcome.kind() == RunOutcome.Kind.STOPPED) {
                terminate(h);
            }
            return outcome;
        } catch (InterruptedException e) {
            // the handle is cleared below: kill ffmpeg here, otherwise the process would outlive the supervisor
            h.forceStop();
            throw e;
        } finally {
            handle = null;
        }
    }

    private RunOutcome supervise(RecordingHandle h, Path dir) throws InterruptedException {
        Instant start = clock.instant();
        Instant lastGrowthAt = start;
        String newestName = null;
        long newestSize = -1;
        boolean stableReset = false;
        boolean switchPending = false;
        String switchBaseline = null;

        while (true) {
            if (h.completion().isDone()) {
                return exitOutcome(h);
            }
            if (stopping) {
                return RunOutcome.stopped();
            }
            Instant now = clock.instant();

            // output growth watchdog
            Optional<LocalSegment> newest = newestOfRun(dir, runStart);
            boolean grew = false;
            if (newest.isPresent()) {
                LocalSegment n = newest.get();
                String name = n.name().fileName();
                if (!name.equals(newestName) || n.size() > newestSize) {
                    grew = true;
                    newestName = name;
                    newestSize = n.size();
                }
            }
            if (grew) {
                lastGrowthAt = now;
            }

            boolean progressed;
            Instant progressAt;
            synchronized (progressLock) {
                progressed = progressSeen;
                progressSeen = false;
                progressAt = lastProgressAt;
            }
            if (progressed || grew) {
                markRecording(dir);
            }
            if (state == CameraState.RECORDING && !stableReset && recordingSince != null
                    && Duration.between(recordingSince, now).compareTo(recording.segmentDuration()) > 0) {
                backoff.reset();
                stableReset = true;
            }

            // stall watchdog
            Duration stall = recording.stallTimeout();
            String stallCause = null;
            Instant lastProgress = progressAt != null ? progressAt : start;
            if (Duration.between(lastProgress, now).compareTo(stall) > 0) {
                stallCause = "no ffmpeg progress for " + stall.toSeconds() + " s";
            } else if (Duration.between(lastGrowthAt, now).compareTo(stall) > 0) {
                stallCause = "no segment file growth in " + dir + " for " + stall.toSeconds() + " s";
            }
            if (stallCause != null) {
                log.warn("Camera {}: ffmpeg stalled ({}), killing it", camera, stallCause);
                h.forceStop();
                awaitCompletion(h, KILL_WAIT_TIMEOUT);
                return RunOutcome.failed("ffmpeg stalled: " + stallCause, false);
            }

            // output directory switch at the next segment boundary
            Path desired = outputs.outputDirectory(camera);
            if (!desired.equals(dir)) {
                if (!switchPending) {
                    switchPending = true;
                    switchBaseline = newestName;
                    log.info("Camera {}: output directory changes to {}, switching at the next segment", camera,
                            desired);
                }
                boolean boundary = newestName != null && !newestName.equals(switchBaseline);
                if (boundary || state != CameraState.RECORDING) {
                    log.info("Camera {}: restarting ffmpeg to write to {}", camera, desired);
                    terminate(h);
                    return RunOutcome.switched();
                }
            } else if (switchPending) {
                switchPending = false;
                log.info("Camera {}: output directory switch to another directory cancelled, staying on {}",
                        camera, dir);
            }

            checkOffline(now);
            sleepPoll(pollInterval);
        }
    }

    private void afterRun(RunOutcome outcome) throws InterruptedException {
        if (outcome.kind() != RunOutcome.Kind.FAILED) {
            return; // SWITCHED: restart immediately on the new directory
        }
        Duration delay;
        if (outcome.noSpace()) {
            Path before = currentDirectory;
            outputs.reportNoSpace(camera);
            delay = Objects.equals(outputs.outputDirectory(camera), before) ? backoff.nextDelay() : Duration.ZERO;
        } else {
            delay = backoff.nextDelay();
        }
        lastError = RtspUrls.mask(outcome.cause());
        if (state == CameraState.RECORDING) {
            notRecordingSince = clock.instant();
            setState(CameraState.RECONNECTING);
        }
        log.warn("Camera {}: {}; restarting ffmpeg in {} s", camera, lastError, delay.toMillis() / 1000.0);
        waitFor(delay);
    }

    /** graceStop, then forceStop after 10 s; waits for the process to end. */
    private void terminate(RecordingHandle h) throws InterruptedException {
        h.graceStop();
        if (!awaitCompletion(h, GRACE_STOP_TIMEOUT)) {
            log.warn("Camera {}: ffmpeg did not stop within {} s, killing it", camera,
                    GRACE_STOP_TIMEOUT.toSeconds());
            h.forceStop();
            if (!awaitCompletion(h, KILL_WAIT_TIMEOUT)) {
                log.error("Camera {}: ffmpeg still running after kill", camera);
            }
        }
    }

    private RunOutcome exitOutcome(RecordingHandle h) {
        try {
            h.completion().getNow(null);
            return RunOutcome.failed("ffmpeg exited with status 0 (stream ended)", false);
        } catch (CompletionException | java.util.concurrent.CancellationException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            boolean noSpace = cause instanceof FfmpegExitException f ? f.isNoSpaceLeft()
                    : FfmpegExitException.isNoSpaceLeft(cause.getMessage());
            return RunOutcome.failed(RtspUrls.mask(String.valueOf(cause.getMessage())), noSpace);
        }
    }

    private static boolean awaitCompletion(RecordingHandle h, Duration timeout) throws InterruptedException {
        try {
            h.completion().get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (ExecutionException | java.util.concurrent.CancellationException e) {
            return true;
        } catch (TimeoutException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ progress & state

    /** Progress = any of size, frames or output time advancing (with -c copy only the output time is reported). */
    void onProgress(long totalBytes, long frames, long outTimeMicros) {
        synchronized (progressLock) {
            if (totalBytes > lastBytes || frames > lastFrames || outTimeMicros > lastOutTime) {
                lastBytes = Math.max(lastBytes, totalBytes);
                lastFrames = Math.max(lastFrames, frames);
                lastOutTime = Math.max(lastOutTime, outTimeMicros);
                lastProgressAt = clock.instant();
                progressSeen = true;
            }
        }
    }

    private void resetProgress() {
        synchronized (progressLock) {
            lastBytes = 0;
            lastFrames = 0;
            lastOutTime = 0;
            lastProgressAt = null;
            progressSeen = false;
        }
    }

    private void markRecording(Path dir) {
        if (state != CameraState.RECORDING) {
            recordingSince = clock.instant();
            lastError = null;
            log.info("Camera {}: recording to {}", camera, dir);
            setState(CameraState.RECORDING);
        }
    }

    private void checkOffline(Instant now) {
        if (state == CameraState.RECONNECTING && notRecordingSince != null
                && Duration.between(notRecordingSince, now).compareTo(offlineAfter) >= 0) {
            log.warn("Camera {}: not recording for {} s, now OFFLINE ({})", camera, offlineAfter.toSeconds(), lastError);
            setState(CameraState.OFFLINE);
        }
    }

    private void setState(CameraState newState) {
        if (state == newState) {
            return;
        }
        state = newState;
        try {
            events.publishEvent(new CameraStateChangedEvent(camera, newState, RtspUrls.mask(lastError),
                    clock.instant()));
        } catch (RuntimeException e) {
            log.warn("Camera {}: state change listener failed: {}", camera, e.toString());
        }
    }

    private boolean clockIsSane() {
        int year = LocalDate.now(clock).getYear();
        if (year >= MIN_YEAR) {
            return true;
        }
        lastError = "system clock not synchronised (year " + year + "), waiting before recording";
        log.warn("Camera {}: {}", camera, lastError);
        return false;
    }

    // ------------------------------------------------------------------ helpers

    private Optional<LocalSegment> newestOfRun(Path dir, LocalDateTime since) {
        try {
            return SegmentFiles.newest(SegmentFiles.list(dir, camera).stream()
                    .filter(s -> !s.name().start().isBefore(since))
                    .toList());
        } catch (RuntimeException e) {
            log.debug("Camera {}: cannot list {}: {}", camera, dir, e.toString());
            return Optional.empty();
        }
    }

    /** Waits {@code delay} (clock-based), checking the offline threshold; returns early on stop. */
    private void waitFor(Duration delay) throws InterruptedException {
        Instant deadline = clock.instant().plus(delay);
        while (!stopping) {
            Instant now = clock.instant();
            checkOffline(now);
            if (!now.isBefore(deadline)) {
                return;
            }
            Duration remaining = Duration.between(now, deadline);
            sleepPoll(remaining.compareTo(pollInterval) < 0 ? remaining : pollInterval);
        }
    }

    private void sleepPoll(Duration d) throws InterruptedException {
        long millis = Math.max(1, d.toMillis());
        synchronized (monitor) {
            if (!stopping) {
                monitor.wait(millis);
            }
        }
    }

    record RunOutcome(Kind kind, String cause, boolean noSpace) {

        enum Kind { STOPPED, SWITCHED, FAILED }

        static RunOutcome stopped() {
            return new RunOutcome(Kind.STOPPED, null, false);
        }

        static RunOutcome switched() {
            return new RunOutcome(Kind.SWITCHED, null, false);
        }

        static RunOutcome failed(String cause, boolean noSpace) {
            return new RunOutcome(Kind.FAILED, cause, noSpace);
        }
    }
}

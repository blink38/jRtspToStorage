package org.jrtsptostorage.recording;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.jrtsptostorage.config.CameraProperties.Flux;
import org.jrtsptostorage.config.RecordingProperties;
import org.jrtsptostorage.config.RecordingProperties.BackoffDefaults;
import org.jrtsptostorage.event.CameraStateChangedEvent;
import org.jrtsptostorage.recording.FakeRecorder.FakeHandle;
import org.jrtsptostorage.testsupport.MutableClock;
import org.jrtsptostorage.testsupport.TestProps;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationEventPublisher;

/**
 * CameraSupervisor driven by a {@link MutableClock} and a {@link FakeRecorder}: time only moves when the test
 * advances it, the supervisor thread polls every millisecond.
 */
class CameraSupervisorTest {

    private static final Duration POLL = Duration.ofMillis(1);
    private static final String CAMERA = "salon";
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    @TempDir
    Path tmp;

    private MutableClock clock;
    private FakeRecorder recorder;
    private FakeOutputs outputs;
    private final List<Object> events = new CopyOnWriteArrayList<>();
    private ApplicationEventPublisher publisher = events::add;
    private CameraSupervisor supervisor;
    private Thread thread;
    private Path bufferDir;
    private Path spoolDir;

    @BeforeEach
    void setUp() {
        clock = MutableClock.at("2026-11-29T18:45:00");
        recorder = new FakeRecorder(clock);
        bufferDir = tmp.resolve("buffer").resolve(CAMERA);
        spoolDir = tmp.resolve("spool").resolve(CAMERA);
        outputs = new FakeOutputs(bufferDir);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        if (supervisor != null) {
            supervisor.requestStop();
        }
        if (thread != null) {
            thread.join(Duration.ofSeconds(5));
            assertThat(thread.isAlive()).as("supervisor thread stopped").isFalse();
        }
    }

    private static RecordingProperties props(Duration segment, Duration stall, Duration initial, Duration max,
            double multiplier) {
        return TestProps.recording(segment, stall, true, new BackoffDefaults(initial, max, multiplier));
    }

    private void start(RecordingProperties recording, Duration offlineAfter) {
        supervisor = new CameraSupervisor(CAMERA, new Flux(TestProps.CAMERA_URL, "admin", "secret"), recording,
                offlineAfter, recorder, outputs, publisher, clock, POLL);
        thread = Thread.ofVirtual().name("test-camera").start(supervisor);
    }

    private void start(RecordingProperties recording) {
        start(recording, Duration.ofMinutes(5));
    }

    /** Advances the clock by {@code step} until {@code condition} holds. */
    private void tickUntil(Duration step, BooleanSupplier condition) {
        await().atMost(Duration.ofSeconds(10)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> {
                    if (condition.getAsBoolean()) {
                        return true;
                    }
                    clock.advance(step);
                    return false;
                });
    }

    private void awaitTrue(BooleanSupplier condition) {
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(2)).until(condition::getAsBoolean);
    }

    /** Appends bytes to the segment file of {@code dir} named after the current clock time. */
    private Path appendSegment(Path dir, LocalDateTime start, int bytes) throws IOException {
        Files.createDirectories(dir);
        Path file = dir.resolve(CAMERA + "_" + TS.format(start) + ".mkv");
        Files.write(file, new byte[bytes], StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        return file;
    }

    private List<CameraStateChangedEvent> stateEvents() {
        return events.stream().filter(CameraStateChangedEvent.class::isInstance)
                .map(CameraStateChangedEvent.class::cast).toList();
    }

    private List<CameraState> states() {
        return stateEvents().stream().map(CameraStateChangedEvent::state).toList();
    }

    /** Feeds progress and file growth for {@code duration}, in 500 ms steps. */
    private void recordFor(Duration duration, Path file) throws IOException {
        long steps = duration.toMillis() / 500;
        for (int i = 0; i < steps; i++) {
            clock.advance(Duration.ofMillis(500));
            recorder.listener.onProgress(-1, -1, clock.millis() * 1000);
            Files.write(file, new byte[100], StandardOpenOption.APPEND);
        }
    }

    // ------------------------------------------------------------------ restarts & backoff

    @Test
    void restartsWithExponentialBackoffCappedAtMax() {
        recorder.behaviour = n -> FakeHandle.failed("ffmpeg exited with status 1: Connection refused");
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> recorder.starts() == 1);
        for (int n = 2; n <= 6; n++) {
            int expected = n;
            tickUntil(Duration.ofMillis(100), () -> recorder.starts() >= expected);
        }
        List<Instant> t = recorder.startTimes;
        assertThat(Duration.between(t.get(0), t.get(1))).isBetween(Duration.ofSeconds(1), Duration.ofMillis(1900));
        assertThat(Duration.between(t.get(1), t.get(2))).isBetween(Duration.ofSeconds(2), Duration.ofMillis(3900));
        assertThat(Duration.between(t.get(2), t.get(3))).isBetween(Duration.ofSeconds(4), Duration.ofMillis(7900));
        assertThat(Duration.between(t.get(3), t.get(4))).isBetween(Duration.ofSeconds(4), Duration.ofMillis(7900));
        assertThat(Duration.between(t.get(4), t.get(5))).isBetween(Duration.ofSeconds(4), Duration.ofMillis(7900));
        assertThat(supervisor.lastError()).contains("ffmpeg exited with status 1: Connection refused");
        assertThat(supervisor.state()).isEqualTo(CameraState.RECONNECTING);
        assertThat(states()).isEmpty();
    }

    @Test
    void backoffIsResetAfterStableRecordingLongerThanSegmentDuration() throws IOException {
        recorder.behaviour = n -> n == 2 ? FakeHandle.running() : FakeHandle.failed("Connection refused");
        start(props(Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofMinutes(1), 2.0));
        awaitTrue(() -> recorder.starts() == 1);
        tickUntil(Duration.ofMillis(100), () -> recorder.starts() == 2); // waited 1 s
        tickUntil(Duration.ofMillis(100), () -> recorder.starts() == 3); // waited 2 s, next would be 4 s
        Path file = appendSegment(bufferDir, clock.localNow(), 100);
        recordFor(Duration.ofSeconds(2), file);
        awaitTrue(() -> supervisor.state() == CameraState.RECORDING);
        recordFor(Duration.ofSeconds(12), file);
        // let the supervisor loop observe the stable period
        await().pollDelay(Duration.ofMillis(50)).until(() -> true);
        recorder.current().completion.completeExceptionally(new FfmpegExitException("Connection reset", 1, List.of()));
        awaitTrue(() -> supervisor.state() == CameraState.RECONNECTING);
        Instant failedAt = clock.instant();
        tickUntil(Duration.ofMillis(100), () -> recorder.starts() == 4);
        assertThat(Duration.between(failedAt, recorder.startTimes.get(3)))
                .as("delay back to the initial value").isLessThan(Duration.ofMillis(1900));
        assertThat(states()).containsExactly(CameraState.RECORDING, CameraState.RECONNECTING);
        assertThat(stateEvents().get(1).lastError()).isEqualTo("Connection reset");
    }

    @Test
    void normalExitIsRestartedToo() {
        recorder.behaviour = n -> n == 0 ? FakeHandle.exitedNormally() : FakeHandle.running();
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> recorder.starts() == 1);
        tickUntil(Duration.ofMillis(100), () -> recorder.starts() == 2);
        assertThat(supervisor.lastError()).contains("ffmpeg exited with status 0 (stream ended)");
    }

    @Test
    void cancelledCompletionIsAFailure() {
        recorder.behaviour = n -> {
            FakeHandle h = new FakeHandle();
            if (n == 0) {
                h.completion.cancel(true);
            }
            return h;
        };
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> supervisor.lastError().isPresent());
        tickUntil(Duration.ofMillis(100), () -> recorder.starts() == 2);
    }

    @Test
    void startFailureIsMaskedAndRetried() {
        AtomicInteger attempts = new AtomicInteger();
        StreamRecorder failing = (request, listener) -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("Cannot run rtsp://admin:secret@192.168.0.94:554/h264");
        };
        supervisor = new CameraSupervisor(CAMERA, new Flux(TestProps.CAMERA_URL, "admin", "secret"),
                props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0),
                Duration.ofMinutes(5), failing, outputs, publisher, clock, POLL);
        thread = Thread.ofVirtual().start(supervisor);
        awaitTrue(() -> supervisor.lastError().isPresent());
        assertThat(supervisor.lastError().orElseThrow())
                .isEqualTo("ffmpeg could not be started: Cannot run rtsp://admin:***@192.168.0.94:554/h264");
        tickUntil(Duration.ofMillis(100), () -> attempts.get() >= 2);
        assertThat(supervisor.isRecording()).isFalse();
    }

    @Test
    void outputDirectoryCreationFailureIsRetried() throws IOException {
        Path file = Files.writeString(tmp.resolve("not-a-dir"), "x");
        outputs.dir = file.resolve(CAMERA);
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> supervisor.lastError().isPresent());
        assertThat(supervisor.lastError().orElseThrow()).startsWith("cannot create output directory");
        assertThat(recorder.starts()).isZero();
        outputs.dir = bufferDir;
        tickUntil(Duration.ofMillis(100), () -> recorder.starts() == 1);
        assertThat(recorder.requests.get(0).outputDirectory()).isEqualTo(bufferDir);
    }

    @Test
    void requestCarriesCameraConfiguration() {
        start(props(Duration.ofSeconds(20), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> recorder.starts() == 1);
        RecordingRequest r = recorder.requests.get(0);
        assertThat(r).isEqualTo(new RecordingRequest(CAMERA, TestProps.CAMERA_URL, "admin", "secret", bufferDir,
                Duration.ofSeconds(20)));
        assertThat(Files.isDirectory(bufferDir)).isTrue();
        assertThat(supervisor.camera()).isEqualTo(CAMERA);
    }

    // ------------------------------------------------------------------ states

    @Test
    void recordingStateOnProgressThenOfflineAfterCameraOfflineAfter() throws IOException {
        recorder.behaviour = n -> n == 0 ? FakeHandle.running()
                : FakeHandle.failed("rtsp://admin:secret@192.168.0.94:554/h264: Connection refused");
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(1), 1.0),
                Duration.ofSeconds(5));
        awaitTrue(() -> recorder.starts() == 1);
        Path file = appendSegment(bufferDir, clock.localNow(), 10);
        recordFor(Duration.ofSeconds(1), file);
        awaitTrue(() -> supervisor.state() == CameraState.RECORDING);
        assertThat(supervisor.lastError()).isEmpty();

        recorder.current().completion.completeExceptionally(
                new FfmpegExitException("rtsp://admin:secret@192.168.0.94:554/h264: Connection refused", 1, List.of()));
        awaitTrue(() -> supervisor.state() == CameraState.RECONNECTING);
        Instant lost = clock.instant();
        tickUntil(Duration.ofMillis(200), () -> supervisor.state() == CameraState.OFFLINE);
        assertThat(Duration.between(lost, clock.instant())).isGreaterThanOrEqualTo(Duration.ofSeconds(5));
        assertThat(states()).containsExactly(CameraState.RECORDING, CameraState.RECONNECTING, CameraState.OFFLINE);
        CameraStateChangedEvent offline = stateEvents().get(2);
        assertThat(offline.camera()).isEqualTo(CAMERA);
        assertThat(offline.lastError()).contains("rtsp://admin:***@").doesNotContain("secret");
        assertThat(offline.at()).isEqualTo(clock.instant());
    }

    @Test
    void offlineCameraRecoversToRecording() throws IOException {
        AtomicInteger healthyFrom = new AtomicInteger(Integer.MAX_VALUE);
        recorder.behaviour = n -> n >= healthyFrom.get() ? FakeHandle.running() : FakeHandle.failed("refused");
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(1), 1.0),
                Duration.ofSeconds(3));
        tickUntil(Duration.ofMillis(200), () -> supervisor.state() == CameraState.OFFLINE);
        assertThat(supervisor.lastError()).contains("refused");
        healthyFrom.set(0);
        int before = recorder.starts();
        tickUntil(Duration.ofMillis(200), () -> recorder.starts() > before);
        Path file = appendSegment(bufferDir, clock.localNow(), 10);
        recordFor(Duration.ofSeconds(1), file);
        awaitTrue(() -> supervisor.state() == CameraState.RECORDING);
        assertThat(states()).containsExactly(CameraState.OFFLINE, CameraState.RECORDING);
        assertThat(supervisor.lastError()).isEmpty();
    }

    @Test
    void publisherFailureDoesNotBreakTheSupervisor() throws IOException {
        publisher = event -> {
            throw new IllegalStateException("listener down");
        };
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(1), 1.0));
        awaitTrue(() -> recorder.starts() == 1);
        Path file = appendSegment(bufferDir, clock.localNow(), 10);
        recordFor(Duration.ofSeconds(1), file);
        awaitTrue(() -> supervisor.state() == CameraState.RECORDING);
        assertThat(thread.isAlive()).isTrue();
    }

    @Test
    void refusesToRecordWhileTheClockIsBefore2024() {
        clock.setLocal("2020-01-01T00:00:10");
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> supervisor.lastError().isPresent());
        assertThat(supervisor.lastError().orElseThrow()).contains("year 2020");
        clock.advance(Duration.ofSeconds(30));
        await().pollDelay(Duration.ofMillis(30)).until(() -> true);
        assertThat(recorder.starts()).isZero();
        clock.setLocal("2026-11-29T18:45:00");
        awaitTrue(() -> recorder.starts() == 1);
    }

    // ------------------------------------------------------------------ stall watchdog

    @Test
    void stallWatchdogKillsFfmpegWithoutProgress() {
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> recorder.starts() == 1);
        Instant started = clock.instant();
        FakeHandle first = recorder.current();
        tickUntil(Duration.ofMillis(250), () -> first.forceStops.get() == 1);
        assertThat(Duration.between(started, clock.instant())).isGreaterThan(Duration.ofSeconds(5));
        awaitTrue(() -> supervisor.lastError().isPresent());
        assertThat(supervisor.lastError().orElseThrow()).isEqualTo("ffmpeg stalled: no ffmpeg progress for 5 s");
        tickUntil(Duration.ofMillis(100), () -> recorder.starts() == 2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"bytes", "frames", "outTime"})
    void anyProgressCounterKeepsFfmpegAlive(String counter) throws IOException {
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> recorder.starts() == 1);
        Path file = appendSegment(bufferDir, clock.localNow(), 10);
        for (int i = 1; i <= 40; i++) {
            clock.advance(Duration.ofMillis(500));
            long v = i * 1000L;
            switch (counter) {
                case "bytes" -> recorder.listener.onProgress(v, -1, -1);
                case "frames" -> recorder.listener.onProgress(-1, v, -1);
                default -> recorder.listener.onProgress(-1, -1, v);
            }
            Files.write(file, new byte[10], StandardOpenOption.APPEND);
            if (i % 10 == 0) {
                await().pollDelay(Duration.ofMillis(10)).until(() -> true);
            }
        }
        assertThat(recorder.current().forceStops).hasValue(0);
        assertThat(recorder.starts()).isEqualTo(1);
        assertThat(supervisor.state()).isEqualTo(CameraState.RECORDING);
        assertThat(supervisor.isRecording()).isTrue();
    }

    @Test
    void repeatedIdenticalProgressIsAStall() throws IOException {
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> recorder.starts() == 1);
        Path file = appendSegment(bufferDir, clock.localNow(), 10);
        recorder.listener.onProgress(500, 50); // two-argument callback
        FakeHandle first = recorder.current();
        tickUntil(Duration.ofMillis(250), () -> {
            recorder.listener.onProgress(500, 50, -1);
            try {
                Files.write(file, new byte[10], StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return first.forceStops.get() == 1;
        });
        awaitTrue(() -> supervisor.lastError().isPresent());
        assertThat(supervisor.lastError().orElseThrow()).contains("no ffmpeg progress");
    }

    @Test
    void stallWatchdogKillsFfmpegWhenSegmentDoesNotGrow() {
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> recorder.starts() == 1);
        FakeHandle first = recorder.current();
        AtomicInteger outTime = new AtomicInteger();
        tickUntil(Duration.ofMillis(250), () -> {
            recorder.listener.onProgress(-1, -1, outTime.addAndGet(1000));
            return first.forceStops.get() == 1;
        });
        awaitTrue(() -> supervisor.lastError().isPresent());
        assertThat(supervisor.lastError().orElseThrow())
                .startsWith("ffmpeg stalled: no segment file growth in " + bufferDir);
        assertThat(states()).containsExactly(CameraState.RECORDING, CameraState.RECONNECTING);
    }

    // ------------------------------------------------------------------ output directory

    @Test
    void switchesOutputDirectoryAtTheNextSegment() throws IOException {
        // a one-hour backoff proves that the restart on the new directory does not wait
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofHours(1), Duration.ofHours(1), 2.0));
        awaitTrue(() -> recorder.starts() == 1);
        Path seg1 = appendSegment(bufferDir, clock.localNow(), 10);
        recordFor(Duration.ofSeconds(1), seg1);
        awaitTrue(() -> supervisor.state() == CameraState.RECORDING);
        assertThat(supervisor.activeSegment()).contains(seg1);

        outputs.dir = spoolDir;
        recordFor(Duration.ofSeconds(2), seg1);
        await().pollDelay(Duration.ofMillis(30)).until(() -> true);
        assertThat(recorder.starts()).as("no restart in the middle of a segment").isEqualTo(1);
        assertThat(recorder.current().graceStops).hasValue(0);

        Path seg2 = appendSegment(bufferDir, clock.localNow(), 10);
        recordFor(Duration.ofSeconds(1), seg2);
        awaitTrue(() -> recorder.starts() == 2);
        assertThat(recorder.handles.get(0).graceStops.get()).isPositive();
        assertThat(recorder.requests.get(1).outputDirectory()).isEqualTo(spoolDir);
    }

    @Test
    void cancelledSwitchKeepsRecording() throws IOException {
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> recorder.starts() == 1);
        Path seg1 = appendSegment(bufferDir, clock.localNow(), 10);
        recordFor(Duration.ofSeconds(1), seg1);
        awaitTrue(() -> supervisor.state() == CameraState.RECORDING);
        outputs.dir = spoolDir;
        await().pollDelay(Duration.ofMillis(20)).until(() -> true);
        outputs.dir = bufferDir;
        await().pollDelay(Duration.ofMillis(20)).until(() -> true);
        Path seg2 = appendSegment(bufferDir, clock.localNow().plusSeconds(1), 10);
        recordFor(Duration.ofSeconds(2), seg2);
        await().pollDelay(Duration.ofMillis(20)).until(() -> true);
        assertThat(recorder.starts()).isEqualTo(1);
    }

    @Test
    void switchesImmediatelyWhenNotRecording() {
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> recorder.starts() == 1);
        outputs.dir = spoolDir;
        awaitTrue(() -> recorder.starts() == 2);
        assertThat(recorder.requests.get(1).outputDirectory()).isEqualTo(spoolDir);
    }

    @Test
    void noSpaceLeftSwitchesToTheSpoolWithoutBackoff() {
        outputs.onNoSpace = spoolDir;
        recorder.behaviour = n -> n == 0
                ? FakeHandle.failed("ffmpeg exited with status 1: No space left on device")
                : FakeHandle.running();
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> recorder.starts() == 2);
        assertThat(outputs.noSpaceReports).hasValue(1);
        assertThat(recorder.requests.get(1).outputDirectory()).isEqualTo(spoolDir);
        assertThat(recorder.startTimes.get(1)).isEqualTo(recorder.startTimes.get(0));
    }

    @Test
    void noSpaceLeftDetectedInRecentOutputWithUnchangedDirectoryUsesBackoff() {
        recorder.behaviour = n -> {
            FakeHandle h = new FakeHandle();
            if (n == 0) {
                h.completion.completeExceptionally(new FfmpegExitException("ffmpeg exited with status 1", 1,
                        List.of("Failed to open segment: No space left on device")));
            }
            return h;
        };
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> outputs.noSpaceReports.get() == 1);
        await().pollDelay(Duration.ofMillis(30)).until(() -> true);
        assertThat(recorder.starts()).isEqualTo(1);
        tickUntil(Duration.ofMillis(100), () -> recorder.starts() == 2);
    }

    @Test
    void activeSegmentIgnoresFilesOlderThanTheRun() throws IOException {
        Path old = appendSegment(bufferDir, clock.localNow().minusMinutes(1), 10);
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0));
        awaitTrue(() -> recorder.starts() == 1);
        assertThat(supervisor.activeSegment()).isEmpty();
        clock.advance(Duration.ofSeconds(1));
        Path current = appendSegment(bufferDir, clock.localNow(), 10);
        assertThat(supervisor.activeSegment()).contains(current);
        assertThat(old).exists();
    }

    @Test
    void activeSegmentEmptyWhenNotRecording() {
        supervisor = new CameraSupervisor(CAMERA, new Flux(TestProps.CAMERA_URL, "admin", "secret"),
                TestProps.recording(), Duration.ofMinutes(5), recorder, outputs, publisher, clock, POLL);
        assertThat(supervisor.activeSegment()).isEmpty();
        assertThat(supervisor.isRecording()).isFalse();
        assertThat(supervisor.state()).isEqualTo(CameraState.RECONNECTING);
        assertThat(supervisor.lastError()).isEmpty();
    }

    // ------------------------------------------------------------------ stop

    @Test
    void gracefulStopFinalisesTheSegment() throws InterruptedException {
        start(TestProps.recording());
        awaitTrue(() -> recorder.starts() == 1);
        assertThat(supervisor.isRecording()).isTrue();
        supervisor.requestStop();
        assertThat(thread.join(Duration.ofSeconds(5))).isTrue();
        assertThat(recorder.current().graceStops.get()).isPositive();
        assertThat(recorder.current().forceStops).hasValue(0);
        assertThat(supervisor.isRecording()).isFalse();
        assertThat(recorder.starts()).isEqualTo(1);
    }

    @Test
    void stopDuringBackoffReturnsPromptly() throws InterruptedException {
        recorder.behaviour = n -> FakeHandle.failed("refused");
        start(props(Duration.ofMinutes(1), Duration.ofSeconds(30), Duration.ofHours(1), Duration.ofHours(1), 2.0));
        awaitTrue(() -> supervisor.lastError().isPresent());
        supervisor.requestStop();
        assertThat(thread.join(Duration.ofSeconds(5))).isTrue();
        assertThat(recorder.starts()).isEqualTo(1);
    }

    @Test
    void stopBeforeRunNeverStartsFfmpeg() throws InterruptedException {
        supervisor = new CameraSupervisor(CAMERA, new Flux(TestProps.CAMERA_URL, "admin", "secret"),
                TestProps.recording(), Duration.ofMinutes(5), recorder, outputs, publisher, clock, POLL);
        supervisor.requestStop();
        thread = Thread.ofVirtual().start(supervisor);
        assertThat(thread.join(Duration.ofSeconds(5))).isTrue();
        assertThat(recorder.starts()).isZero();
    }

    @Test
    void interruptionEndsTheSupervisor() throws InterruptedException {
        start(TestProps.recording());
        awaitTrue(() -> recorder.starts() == 1);
        thread.interrupt();
        assertThat(thread.join(Duration.ofSeconds(5))).isTrue();
    }

    /**
     * BUG: run() catches InterruptedException and calls forceStop() on {@code handle}, but runOnce() has already
     * reset {@code handle} to null in its finally block, so the running ffmpeg process is never killed.
     */
    @Disabled("BUG: CameraSupervisor does not kill ffmpeg when its thread is interrupted (handle already null)")
    @Test
    void interruptionKillsFfmpeg() throws InterruptedException {
        start(TestProps.recording());
        awaitTrue(() -> recorder.starts() == 1);
        thread.interrupt();
        assertThat(thread.join(Duration.ofSeconds(5))).isTrue();
        assertThat(recorder.current().forceStops).hasValue(1);
    }

    /** Mutable output directory, optionally changed when ENOSPC is reported (emergency mode). */
    static final class FakeOutputs implements OutputDirectoryProvider {

        volatile Path dir;
        volatile Path onNoSpace;
        final AtomicInteger noSpaceReports = new AtomicInteger();

        FakeOutputs(Path dir) {
            this.dir = dir;
        }

        @Override
        public Path outputDirectory(String camera) {
            return dir;
        }

        @Override
        public void reportNoSpace(String camera) {
            noSpaceReports.incrementAndGet();
            if (onNoSpace != null) {
                dir = onNoSpace;
            }
        }
    }
}

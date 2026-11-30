package org.jrtsptostorage.spool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jrtsptostorage.config.BufferProperties;
import org.jrtsptostorage.config.LifecyclePhases;
import org.jrtsptostorage.config.SpoolProperties;
import org.jrtsptostorage.event.SegmentsDroppedEvent;
import org.jrtsptostorage.event.SpoolUsageEvent;
import org.jrtsptostorage.recording.RecordingStatus;
import org.jrtsptostorage.spool.SegmentScannerTest.FakeRecordingStatus;
import org.jrtsptostorage.testsupport.MutableClock;
import org.jrtsptostorage.testsupport.TestProps;
import org.jrtsptostorage.util.SegmentName;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;

class BufferManagerTest {

    private static final long MB = 1_048_576;

    @TempDir
    Path tmp;

    private Path buffer;
    private Path spool;
    private MutableClock clock;
    private UploadStateStore store;
    private final FakeRecordingStatus status = new FakeRecordingStatus();
    private final List<Object> events = new CopyOnWriteArrayList<>();
    private ApplicationEventPublisher publisher = events::add;
    private RecordingStatus providedStatus = status;

    @BeforeEach
    void setUp() {
        buffer = tmp.resolve("buffer");
        spool = tmp.resolve("spool");
        clock = MutableClock.at("2026-11-29T18:50:00");
        status.recording.add("salon");
    }

    @SuppressWarnings("unchecked")
    private BufferManager manager(BufferProperties bufferProps, SpoolProperties spoolProps) {
        store = new UploadStateStore(bufferProps, spoolProps);
        ObjectProvider<RecordingStatus> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenAnswer(inv -> providedStatus);
        return new BufferManager(bufferProps, spoolProps, TestProps.camera("salon", "nas", "minio"), store, provider,
                publisher, clock);
    }

    private BufferManager manager(long bufferMax, long spoolMax) {
        return manager(TestProps.buffer(buffer, bufferMax, 70, 90, 50, Duration.ofMinutes(2)),
                TestProps.spool(spool, spoolMax));
    }

    /** Segment {@code salon_20261129_18<mmss>.mkv} of {@code size} bytes, last modified {@code age} ago. */
    private Path segment(Path root, String mmss, int size, Duration age) throws IOException {
        Path dir = Files.createDirectories(root.resolve("salon"));
        Path file = Files.write(dir.resolve("salon_20261129_18" + mmss + ".mkv"), new byte[size]);
        Files.setLastModifiedTime(file, FileTime.from(clock.instant().minus(age)));
        return file;
    }

    private static SegmentName name(Path file) {
        return SegmentName.parse(file).orElseThrow();
    }

    private <T> List<T> events(Class<T> type) {
        return events.stream().filter(type::isInstance).map(type::cast).toList();
    }

    // ------------------------------------------------------------------ max-wait

    @Test
    void finishedSegmentsNotUploadedAfterMaxWaitGoToTheSpool() throws IOException {
        BufferManager m = manager(100 * MB, 100 * MB);
        Path old = segment(buffer, "4500", 10, Duration.ofMinutes(5));
        Path oldUploaded = segment(buffer, "4600", 10, Duration.ofMinutes(4));
        store.markUploaded(name(oldUploaded), "nas");
        store.markUploaded(name(oldUploaded), "minio");
        Path oldPartlyUploaded = segment(buffer, "4700", 10, Duration.ofMinutes(4));
        store.markUploaded(name(oldPartlyUploaded), "nas");
        Path young = segment(buffer, "4800", 10, Duration.ofSeconds(90));
        Path active = segment(buffer, "4900", 10, Duration.ofMinutes(10)); // newest: being written

        m.cycle();

        assertThat(old).doesNotExist();
        assertThat(spool.resolve("salon").resolve(old.getFileName())).exists();
        assertThat(oldUploaded).exists();
        assertThat(oldPartlyUploaded).doesNotExist();
        assertThat(spool.resolve("salon").resolve(oldPartlyUploaded.getFileName() + ".uploaded-nas")).exists();
        assertThat(young).exists();
        assertThat(active).exists();
        assertThat(m.isEmergency()).isFalse();
    }

    @Test
    void newestSegmentIsMovedWhenTheCameraIsNotRecording() throws IOException {
        status.recording.clear();
        BufferManager m = manager(100 * MB, 100 * MB);
        Path last = segment(buffer, "4900", 10, Duration.ofMinutes(10));
        m.cycle();
        assertThat(last).doesNotExist();
    }

    @Test
    void unknownRecordingStatusKeepsTheNewestSegment() throws IOException {
        providedStatus = null;
        status.recording.clear();
        BufferManager m = manager(100 * MB, 100 * MB);
        Path older = segment(buffer, "4800", 10, Duration.ofMinutes(10));
        Path last = segment(buffer, "4900", 10, Duration.ofMinutes(10));
        m.cycle();
        assertThat(older).doesNotExist();
        assertThat(last).exists();
    }

    // ------------------------------------------------------------------ fallback threshold

    @Test
    void aboveFallbackThresholdOldestFinishedSegmentsMoveFirst() throws IOException {
        BufferManager m = manager(1000, 100 * MB);
        Path s1 = segment(buffer, "4500", 300, Duration.ofSeconds(10));
        Path s2 = segment(buffer, "4600", 300, Duration.ofSeconds(10));
        Path s3 = segment(buffer, "4700", 300, Duration.ofSeconds(10));
        Path active = segment(buffer, "4800", 100, Duration.ZERO);

        m.cycle(); // used 1000 > 700: move s1 -> 700

        assertThat(s1).doesNotExist();
        assertThat(s2).exists();
        assertThat(s3).exists();
        assertThat(active).exists();
        assertThat(spool.resolve("salon").resolve(s1.getFileName())).hasSize(300);
        assertThat(m.isEmergency()).isFalse();
    }

    @Test
    void belowFallbackThresholdNothingMoves() throws IOException {
        BufferManager m = manager(1000, 100 * MB);
        Path s1 = segment(buffer, "4500", 300, Duration.ofSeconds(10));
        Path s2 = segment(buffer, "4600", 300, Duration.ofSeconds(10));
        m.cycle(); // 600 <= 700
        assertThat(s1).exists();
        assertThat(s2).exists();
    }

    // ------------------------------------------------------------------ emergency mode

    @Test
    void emergencyModeAboveEmergencyThresholdUntilBelowRecoveryThreshold() throws IOException {
        BufferManager m = manager(1000, 100 * MB);
        assertThat(m.outputDirectory("salon")).isEqualTo(buffer.resolve("salon"));
        Path active = segment(buffer, "4500", 950, Duration.ZERO);
        m.cycle(); // the active segment cannot move: 950 > 900
        assertThat(m.isEmergency()).isTrue();
        assertThat(m.outputDirectory("salon")).isEqualTo(spool.resolve("salon"));

        Files.write(active, new byte[600]); // between recovery (500) and emergency (900): hysteresis
        m.cycle();
        assertThat(m.isEmergency()).isTrue();

        Files.write(active, new byte[499]);
        m.cycle();
        assertThat(m.isEmergency()).isFalse();
        assertThat(m.outputDirectory("salon")).isEqualTo(buffer.resolve("salon"));
    }

    @Test
    void updateModeBoundaries() {
        BufferManager m = manager(1000, 1000);
        m.updateMode(900, 1000);
        assertThat(m.isEmergency()).as("exactly at the emergency threshold").isFalse();
        m.updateMode(901, 1000);
        assertThat(m.isEmergency()).isTrue();
        m.updateMode(500, 1000);
        assertThat(m.isEmergency()).as("exactly at the recovery threshold").isTrue();
        m.updateMode(499, 1000);
        assertThat(m.isEmergency()).isFalse();
        m.updateMode(10, 0);
        assertThat(m.isEmergency()).isTrue();
    }

    @Test
    void noSpaceLeftSwitchesToEmergencyMode() {
        BufferManager m = manager(1000, 1000);
        m.reportNoSpace("salon");
        assertThat(m.isEmergency()).isTrue();
        assertThat(m.outputDirectory("salon")).isEqualTo(spool.resolve("salon"));
        m.reportNoSpace("salon"); // already in emergency: stays
        assertThat(m.isEmergency()).isTrue();
    }

    // ------------------------------------------------------------------ spool limit

    @Test
    void spoolOverMaxSizeDropsOldestFinishedSegments() throws IOException {
        BufferManager m = manager(100 * MB, 1000);
        Path s1 = segment(spool, "4500", 300, Duration.ofMinutes(5));
        Files.createFile(s1.resolveSibling(s1.getFileName() + ".uploaded-nas"));
        Path s2 = segment(spool, "4600", 300, Duration.ofMinutes(4));
        Path s3 = segment(spool, "4700", 300, Duration.ofMinutes(3));
        Path s4 = segment(spool, "4800", 300, Duration.ofMinutes(2));

        m.cycle(); // 1200 > 1000: drop s1

        assertThat(s1).doesNotExist();
        assertThat(s1.resolveSibling(s1.getFileName() + ".uploaded-nas")).doesNotExist();
        assertThat(s2).exists();
        assertThat(s3).exists();
        assertThat(s4).exists();
        assertThat(events(SegmentsDroppedEvent.class)).singleElement().satisfies(e -> {
            assertThat(e.segmentNames()).containsExactly("salon_20261129_184500.mkv");
            assertThat(e.freedBytes()).isEqualTo(300);
            assertThat(e.at()).isEqualTo(clock.instant());
        });
        assertThat(events(SpoolUsageEvent.class)).singleElement()
                .isEqualTo(new SpoolUsageEvent(900, 1000, clock.instant()));
    }

    @Test
    void spoolLimitNeverDropsTheSegmentBeingWritten() throws IOException {
        BufferManager m = manager(100 * MB, 1000);
        Path active = segment(spool, "4500", 1500, Duration.ZERO);
        m.cycle();
        assertThat(active).exists();
        assertThat(events(SegmentsDroppedEvent.class)).isEmpty();
        assertThat(events(SpoolUsageEvent.class)).singleElement()
                .isEqualTo(new SpoolUsageEvent(1500, 1000, clock.instant()));
    }

    @Test
    void spoolUsageIsPublishedOnEveryCycle() {
        BufferManager m = manager(100 * MB, 8000);
        m.cycle();
        m.cycle();
        assertThat(events(SpoolUsageEvent.class)).hasSize(2)
                .allSatisfy(e -> assertThat(e.usagePercent()).isZero());
    }

    @Test
    void publisherFailureDoesNotBreakTheCycle() throws IOException {
        publisher = event -> {
            throw new IllegalStateException("listener down");
        };
        BufferManager m = manager(100 * MB, 1000);
        segment(spool, "4500", 1500, Duration.ofMinutes(5));
        segment(spool, "4600", 10, Duration.ofMinutes(5));
        assertThatCode(m::cycle).doesNotThrowAnyException();
    }

    // ------------------------------------------------------------------ shutdown

    @Test
    void stopEvacuatesTheWholeBufferToTheSpool() throws IOException {
        BufferManager m = manager(100 * MB, 100 * MB);
        assertThat(m.getPhase()).isEqualTo(LifecyclePhases.BUFFER);
        m.start();
        m.start(); // idempotent
        assertThat(m.isRunning()).isTrue();
        assertThat(buffer).isDirectory();
        assertThat(spool).isDirectory();

        Path s1 = segment(buffer, "4500", 10, Duration.ZERO);
        store.markUploaded(name(s1), "nas");
        Path s2 = segment(buffer, "4600", 10, Duration.ZERO);
        Path otherCamera = Files.write(Files.createDirectories(buffer.resolve("garage"))
                .resolve("garage_20261129_184500.mkv"), new byte[5]);

        m.stop();
        m.stop(); // idempotent
        assertThat(m.isRunning()).isFalse();
        assertThat(s1).doesNotExist();
        assertThat(s2).doesNotExist();
        assertThat(otherCamera).doesNotExist();
        assertThat(spool.resolve("salon").resolve(s1.getFileName())).exists();
        assertThat(spool.resolve("salon").resolve(s1.getFileName() + ".uploaded-nas")).exists();
        assertThat(spool.resolve("salon").resolve(s2.getFileName())).exists();
        assertThat(spool.resolve("garage/garage_20261129_184500.mkv")).exists();
    }

    @Test
    void evacuationWithoutBufferDirectoryIsANoOp() {
        BufferManager m = manager(100 * MB, 100 * MB);
        assertThatCode(m::evacuateBuffer).doesNotThrowAnyException();
    }

    @Test
    void evacuationFailureIsLoggedNotThrown() throws IOException {
        BufferManager m = manager(100 * MB, 100 * MB);
        Path s1 = segment(buffer, "4500", 10, Duration.ZERO);
        Files.createDirectories(spool);
        Files.writeString(spool.resolve("salon"), "not a directory");
        assertThatCode(m::evacuateBuffer).doesNotThrowAnyException();
        assertThat(s1).exists();
    }

    @Test
    void spoolUsageEventPercent() {
        assertThat(new SpoolUsageEvent(800, 1000, clock.instant()).usagePercent()).isEqualTo(80);
        assertThat(new SpoolUsageEvent(5000, 1000, clock.instant()).usagePercent()).isEqualTo(100);
        assertThat(new SpoolUsageEvent(5, 0, clock.instant()).usagePercent()).isZero();
    }

    @Test
    void camerasMapIsUsedForAllConfiguredCameras() throws IOException {
        // a second camera without segments must not disturb the cycle
        store = new UploadStateStore(TestProps.buffer(buffer), TestProps.spool(spool));
        @SuppressWarnings("unchecked")
        ObjectProvider<RecordingStatus> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(status);
        BufferManager m = new BufferManager(TestProps.buffer(buffer, 100 * MB, 70, 90, 50, Duration.ofMinutes(2)),
                TestProps.spool(spool), TestProps.cameras(Map.of("salon", List.of("nas"), "entree", List.of("nas"))),
                store, provider, publisher, clock);
        Path old = segment(buffer, "4500", 10, Duration.ofMinutes(5));
        segment(buffer, "4600", 10, Duration.ZERO);
        m.cycle();
        assertThat(old).doesNotExist();
    }
}

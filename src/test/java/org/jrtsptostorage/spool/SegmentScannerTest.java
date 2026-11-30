package org.jrtsptostorage.spool;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.jrtsptostorage.config.LifecyclePhases;
import org.jrtsptostorage.recording.CameraState;
import org.jrtsptostorage.recording.RecordingStatus;
import org.jrtsptostorage.testsupport.TestProps;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SegmentScannerTest {

    @TempDir
    Path tmp;

    private Path buffer;
    private Path spool;
    private UploadStateStore store;
    private final FakeRecordingStatus status = new FakeRecordingStatus();
    private final List<Segment> submitted = new CopyOnWriteArrayList<>();
    private CompletedSegmentSink sink = submitted::add;
    private SegmentScanner scanner;

    @BeforeEach
    void setUp() {
        buffer = tmp.resolve("buffer");
        spool = tmp.resolve("spool");
        store = new UploadStateStore(TestProps.buffer(buffer), TestProps.spool(spool));
        status.recording.addAll(Set.of("salon", "entree"));
    }

    @AfterEach
    void tearDown() {
        if (scanner != null) {
            scanner.stop();
        }
    }

    private SegmentScanner scanner() {
        scanner = new SegmentScanner(TestProps.cameras(Map.of("salon", List.of("nas"), "entree", List.of("nas"))),
                TestProps.spool(spool), store, status, segment -> sink.submit(segment));
        return scanner;
    }

    private Path file(Path root, String name, int size) throws IOException {
        String camera = name.substring(0, name.indexOf('_'));
        Path dir = Files.createDirectories(root.resolve(camera));
        return Files.write(dir.resolve(name), new byte[size]);
    }

    private List<String> submittedNames() {
        return submitted.stream().map(s -> s.name().fileName()).toList();
    }

    @Test
    void newestSegmentOfARecordingCameraIsNotFinished() throws IOException {
        file(buffer, "salon_20261129_184500.mkv", 10);
        file(buffer, "salon_20261129_184600.mkv", 10);
        scanner().scan(false);
        assertThat(submittedNames()).containsExactly("salon_20261129_184500.mkv");
        assertThat(submitted.get(0).path()).isEqualTo(buffer.resolve("salon/salon_20261129_184500.mkv"));
    }

    @Test
    void newerSegmentInTheSpoolFinishesTheBufferOne() throws IOException {
        file(buffer, "salon_20261129_184500.mkv", 10);
        file(spool, "salon_20261129_184600.mkv", 10);
        scanner().scan(false);
        assertThat(submittedNames()).containsExactly("salon_20261129_184500.mkv");
    }

    @Test
    void newerSegmentInTheBufferFinishesTheSpoolOne() throws IOException {
        file(spool, "salon_20261129_184500.mkv", 10);
        file(buffer, "salon_20261129_184600.mkv", 10);
        scanner().scan(false);
        assertThat(submittedNames()).containsExactly("salon_20261129_184500.mkv");
        assertThat(submitted.get(0).path()).isEqualTo(spool.resolve("salon/salon_20261129_184500.mkv"));
    }

    @Test
    void everythingIsFinishedWhenNoFfmpegRuns() throws IOException {
        status.recording.remove("salon");
        file(buffer, "salon_20261129_184500.mkv", 10);
        file(buffer, "salon_20261129_184600.mkv", 10);
        file(buffer, "entree_20261129_184500.mkv", 10);
        scanner().scan(false);
        assertThat(submittedNames()).containsExactly("salon_20261129_184500.mkv", "salon_20261129_184600.mkv");
    }

    @Test
    void startupScanConsidersEveryFileFinished() throws IOException {
        file(buffer, "salon_20261129_184500.mkv", 10);
        file(spool, "salon_20261129_184600.mkv", 10);
        file(spool, "entree_20261129_184500.mkv", 10);
        scanner().scan(true);
        assertThat(submittedNames()).containsExactlyInAnyOrder("salon_20261129_184500.mkv",
                "salon_20261129_184600.mkv", "entree_20261129_184500.mkv");
    }

    @Test
    void finishedSegmentsAreSubmittedOnlyOnce() throws IOException {
        file(buffer, "salon_20261129_184500.mkv", 10);
        file(buffer, "salon_20261129_184600.mkv", 10);
        SegmentScanner s = scanner();
        s.scan(false);
        s.scan(false);
        assertThat(submittedNames()).containsExactly("salon_20261129_184500.mkv");
        file(buffer, "salon_20261129_184700.mkv", 10);
        s.scan(false);
        assertThat(submittedNames()).containsExactly("salon_20261129_184500.mkv", "salon_20261129_184600.mkv");
    }

    @Test
    void segmentMovedToTheSpoolIsNotResubmitted() throws IOException {
        file(buffer, "salon_20261129_184500.mkv", 10);
        file(buffer, "salon_20261129_184600.mkv", 10);
        SegmentScanner s = scanner();
        s.scan(false);
        store.moveToSpool(submitted.get(0).name());
        s.scan(false);
        assertThat(submitted).hasSize(1);
    }

    @Test
    void segmentIsForgottenOnceItsFileDisappears() throws IOException {
        Path f = file(buffer, "salon_20261129_184500.mkv", 10);
        file(buffer, "salon_20261129_184600.mkv", 10);
        SegmentScanner s = scanner();
        s.scan(false);
        Files.delete(f);
        s.scan(false);
        file(buffer, "salon_20261129_184500.mkv", 10);
        s.scan(false);
        assertThat(submittedNames()).containsExactly("salon_20261129_184500.mkv", "salon_20261129_184500.mkv");
    }

    @Test
    void finishedEmptyFilesAreDeletedButNotTheOneBeingWritten() throws IOException {
        Path emptyFinished = file(buffer, "salon_20261129_184500.mkv", 0);
        Files.createFile(emptyFinished.resolveSibling(emptyFinished.getFileName() + ".uploaded-nas"));
        Path emptyActive = file(buffer, "salon_20261129_184600.mkv", 0);
        scanner().scan(false);
        assertThat(emptyFinished).doesNotExist();
        assertThat(emptyFinished.resolveSibling(emptyFinished.getFileName() + ".uploaded-nas")).doesNotExist();
        assertThat(emptyActive).exists();
        assertThat(submitted).isEmpty();
        status.recording.remove("salon");
        scanner.scan(false);
        assertThat(emptyActive).doesNotExist();
        assertThat(submitted).isEmpty();
    }

    @Test
    void ignoresMarkersTemporaryAndForeignFiles() throws IOException {
        status.recording.clear();
        Path dir = Files.createDirectories(buffer.resolve("salon"));
        Files.createFile(dir.resolve("salon_20261129_184500.mkv.uploaded-nas"));
        Files.createFile(dir.resolve("salon_20261129_184500.mkv.moving"));
        Files.createFile(dir.resolve("salon_20261129_184500.mkv.part"));
        Files.createFile(dir.resolve("notes.txt"));
        Files.write(dir.resolve("entree_20261129_184500.mkv"), new byte[3]);
        scanner().scan(false);
        assertThat(submitted).isEmpty();
        assertThat(dir.resolve("salon_20261129_184500.mkv.moving")).exists();
    }

    @Test
    void failedSubmissionIsRetriedOnTheNextScan() throws IOException {
        status.recording.clear();
        file(buffer, "salon_20261129_184500.mkv", 10);
        AtomicInteger attempts = new AtomicInteger();
        sink = segment -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("queue full");
            }
            submitted.add(segment);
        };
        SegmentScanner s = scanner();
        s.scan(false);
        assertThat(submitted).isEmpty();
        s.scan(false);
        assertThat(submittedNames()).containsExactly("salon_20261129_184500.mkv");
    }

    @Test
    void unreadableCameraDirectoryDoesNotStopOtherCameras() throws IOException {
        status.recording.clear();
        Files.createDirectories(buffer);
        Files.writeString(buffer.resolve("salon"), "not a dir"); // listing salon fails
        file(buffer, "entree_20261129_184500.mkv", 10);
        scanner().scan(false);
        assertThat(submittedNames()).containsExactly("entree_20261129_184500.mkv");
    }

    @Test
    void lifecycleRunsAStartupScanAndAFinalScanOnStop() throws IOException {
        file(buffer, "salon_20261129_184500.mkv", 10);
        SegmentScanner s = scanner();
        assertThat(s.getPhase()).isEqualTo(LifecyclePhases.SCANNER);
        assertThat(s.isRunning()).isFalse();
        s.start();
        s.start(); // idempotent
        assertThat(s.isRunning()).isTrue();
        assertThat(submittedNames()).containsExactly("salon_20261129_184500.mkv");

        file(buffer, "salon_20261129_184600.mkv", 10);
        status.recording.remove("salon"); // recording stopped before the scanner
        s.stop();
        assertThat(s.isRunning()).isFalse();
        assertThat(submittedNames()).containsExactly("salon_20261129_184500.mkv", "salon_20261129_184600.mkv");
        s.stop(); // idempotent
    }

    static final class FakeRecordingStatus implements RecordingStatus {

        final Set<String> recording = ConcurrentHashMap.newKeySet();

        @Override
        public CameraState state(String camera) {
            return CameraState.RECORDING;
        }

        @Override
        public boolean isRecording(String camera) {
            return recording.contains(camera);
        }

        @Override
        public Optional<Path> activeSegment(String camera) {
            return Optional.empty();
        }
    }
}

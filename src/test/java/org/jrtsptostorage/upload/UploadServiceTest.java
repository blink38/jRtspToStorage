package org.jrtsptostorage.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jrtsptostorage.config.LifecyclePhases;
import org.jrtsptostorage.event.StorageReachabilityChangedEvent;
import org.jrtsptostorage.spool.Segment;
import org.jrtsptostorage.spool.UploadStateStore;
import org.jrtsptostorage.storage.RemotePathResolver;
import org.jrtsptostorage.storage.StorageException;
import org.jrtsptostorage.storage.StorageRegistry;
import org.jrtsptostorage.storage.VideoStorage;
import org.jrtsptostorage.testsupport.MutableClock;
import org.jrtsptostorage.testsupport.TestProps;
import org.jrtsptostorage.util.SegmentName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UploadServiceTest {

    private static final Duration WAIT = Duration.ofSeconds(5);

    @TempDir
    Path tmp;

    private Path buffer;
    private Path spool;
    private UploadStateStore store;
    private MutableClock clock;
    private final List<Object> events = new CopyOnWriteArrayList<>();
    private final FakeStorage nas = new FakeStorage("nas", true);
    private final FakeStorage minio = new FakeStorage("minio", false);
    private StorageRegistry registry;
    private UploadService service;

    @BeforeEach
    void setUp() {
        buffer = tmp.resolve("buffer");
        spool = tmp.resolve("spool");
        store = new UploadStateStore(TestProps.buffer(buffer), TestProps.spool(spool));
        clock = MutableClock.at("2026-11-29T18:50:00");
        registry = registry(List.of(nas, minio));
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.stop();
        }
    }

    private static StorageRegistry registry(List<VideoStorage> storages) {
        StorageRegistry registry = mock(StorageRegistry.class);
        when(registry.forCamera("salon")).thenReturn(storages);
        when(registry.forCamera("garage")).thenReturn(List.of());
        for (VideoStorage s : storages) {
            when(registry.get(s.name())).thenReturn(s);
        }
        return registry;
    }

    private UploadService service(Duration retryInitial, Duration retryMax, Duration drain) {
        service = new UploadService(TestProps.upload(2, retryInitial, retryMax, Duration.ofSeconds(2)), registry,
                store, events::add, clock, drain);
        service.start();
        return service;
    }

    private UploadService service() {
        return service(Duration.ofMillis(20), Duration.ofMillis(200), Duration.ofSeconds(5));
    }

    private Segment segment(String camera, int minute) throws IOException {
        SegmentName name = new SegmentName(camera, LocalDateTime.of(2026, 11, 29, 18, minute));
        Path dir = Files.createDirectories(buffer.resolve(camera));
        Path file = Files.write(dir.resolve(name.fileName()), ("video " + minute).getBytes());
        return new Segment(name, file);
    }

    private static String key(Segment s) {
        return RemotePathResolver.remoteKey(s.name());
    }

    private List<StorageReachabilityChangedEvent> reachabilityEvents() {
        return events.stream().filter(StorageReachabilityChangedEvent.class::isInstance)
                .map(StorageReachabilityChangedEvent.class::cast).toList();
    }

    // ------------------------------------------------------------------ nominal

    @Test
    void uploadsToEveryStorageThenDeletesLocally() throws IOException {
        Segment s = segment("salon", 45);
        service().submit(s);
        await().atMost(WAIT).until(() -> Files.notExists(s.path()));
        assertThat(nas.uploads).singleElement().satisfies(u -> {
            assertThat(u.file()).isEqualTo(s.path());
            assertThat(u.key()).isEqualTo("salon/2026/11/29/salon_20261129_184500.mkv");
        });
        assertThat(minio.uploads).singleElement().extracting(FakeStorage.Upload::key)
                .isEqualTo("salon/2026/11/29/salon_20261129_184500.mkv");
        assertThat(nas.files.get(key(s))).asString().isEqualTo("video 45");
        assertThat(s.path().getParent()).isEmptyDirectory();
        assertThat(service.pendingSegments()).isZero();
        assertThat(reachabilityEvents()).isEmpty();
    }

    @Test
    void skipsStoragesAlreadyMarkedUploaded() throws IOException {
        Segment s = segment("salon", 45);
        store.markUploaded(s.name(), "nas");
        service().submit(s);
        await().atMost(WAIT).until(() -> Files.notExists(s.path()));
        assertThat(nas.uploads).isEmpty();
        assertThat(minio.uploads).hasSize(1);
    }

    @Test
    void segmentAlreadyUploadedEverywhereIsDeletedAtOnce() throws IOException {
        Segment s = segment("salon", 45);
        store.markUploaded(s.name(), "nas");
        store.markUploaded(s.name(), "minio");
        service().submit(s);
        assertThat(s.path()).doesNotExist();
        assertThat(nas.uploads).isEmpty();
        assertThat(minio.uploads).isEmpty();
    }

    @Test
    void cameraWithoutStorageKeepsTheSegment() throws IOException {
        Segment s = segment("garage", 45);
        service().submit(s);
        assertThat(service.pendingSegments()).isZero();
        assertThat(s.path()).exists();
    }

    @Test
    void submitIsIdempotentWhileInProgress() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        nas.onUpload = (file, key, attempt) -> block(release);
        Segment s = segment("salon", 45);
        UploadService svc = service();
        svc.submit(s);
        svc.submit(s);
        svc.submit(new Segment(s.name(), spool.resolve("salon").resolve(s.name().fileName())));
        await().atMost(WAIT).until(() -> nas.uploads.size() == 1 && minio.uploads.size() == 1);
        assertThat(svc.pendingSegments()).isEqualTo(1);
        assertThat(s.path()).as("nas has not confirmed yet").exists();
        assertThat(store.isUploaded(s.name(), "minio")).isTrue();
        release.countDown();
        await().atMost(WAIT).until(() -> Files.notExists(s.path()));
        assertThat(nas.uploads).hasSize(1);
        assertThat(minio.uploads).hasSize(1);
    }

    // ------------------------------------------------------------------ failures & retries

    @Test
    void failingStorageIsRetriedWithBackoffWithoutBlockingTheOthers() throws IOException {
        nas.onUpload = (file, key, attempt) -> {
            if (attempt <= 3) {
                throw new StorageException("upload failed", new IOException("Connection reset by rtsp://u:pw@x"));
            }
        };
        Segment s = segment("salon", 45);
        service().submit(s);
        await().atMost(WAIT).until(() -> store.isUploaded(s.name(), "minio"));
        await().atMost(WAIT).until(() -> Files.notExists(s.path()));
        assertThat(nas.uploads).hasSize(4);
        assertThat(minio.uploads).hasSize(1);

        List<Long> gaps = new ArrayList<>();
        for (int i = 1; i < nas.uploads.size(); i++) {
            gaps.add(TimeUnit.NANOSECONDS.toMillis(nas.uploads.get(i).nanoTime() - nas.uploads.get(i - 1).nanoTime()));
        }
        assertThat(gaps.get(0)).isGreaterThanOrEqualTo(19);
        assertThat(gaps.get(1)).isGreaterThanOrEqualTo(39);
        assertThat(gaps.get(2)).isGreaterThanOrEqualTo(79);

        // reachability: one event per transition only
        assertThat(reachabilityEvents()).extracting(StorageReachabilityChangedEvent::storage,
                StorageReachabilityChangedEvent::reachable).containsExactly(
                        org.assertj.core.groups.Tuple.tuple("nas", false), org.assertj.core.groups.Tuple.tuple("nas", true));
        StorageReachabilityChangedEvent down = reachabilityEvents().get(0);
        assertThat(down.lastError()).isEqualTo("upload failed: Connection reset by rtsp://u:***@x");
        assertThat(down.at()).isEqualTo(clock.instant());
        assertThat(reachabilityEvents().get(1).lastError()).isNull();
    }

    @Test
    void runtimeExceptionIsAFailureToo() throws IOException {
        minio.onUpload = (file, key, attempt) -> {
            if (attempt == 1) {
                throw new IllegalStateException();
            }
        };
        Segment s = segment("salon", 45);
        service().submit(s);
        await().atMost(WAIT).until(() -> Files.notExists(s.path()));
        assertThat(minio.uploads).hasSize(2);
        assertThat(reachabilityEvents().get(0).lastError()).isEqualTo("IllegalStateException");
    }

    @Test
    void slowUploadDoesNotBlockOtherSegments() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Segment slow = segment("salon", 45);
        Segment fast = segment("salon", 46);
        nas.onUpload = (file, key, attempt) -> {
            if (key.equals(key(slow))) {
                block(release);
            }
        };
        UploadService svc = service();
        svc.submit(slow);
        svc.submit(fast);
        await().atMost(WAIT).until(() -> Files.notExists(fast.path()));
        assertThat(slow.path()).exists();
        release.countDown();
        await().atMost(WAIT).until(() -> Files.notExists(slow.path()));
    }

    // ------------------------------------------------------------------ live copies

    @Test
    void deletesLiveCopyAfterTheFinalUploadOnLiveCapableStorages() throws IOException {
        Segment s = segment("salon", 45);
        service().submit(s);
        await().atMost(WAIT).until(() -> Files.notExists(s.path()));
        assertThat(nas.events).containsExactly("upload " + key(s), "deleteLive " + key(s));
        assertThat(minio.events).containsExactly("upload " + key(s));
    }

    @Test
    void liveCopyIsNotDeletedWhenLiveStreamingIsDisabled() throws IOException {
        FakeStorage noLive = new FakeStorage("nas2", false);
        registry = registry(List.of(noLive));
        Segment s = segment("salon", 45);
        service().submit(s);
        await().atMost(WAIT).until(() -> Files.notExists(s.path()));
        assertThat(noLive.events).containsExactly("upload " + key(s));
    }

    @Test
    void liveDeletionFailureDoesNotFailTheUpload() throws IOException {
        nas.deleteLiveFailure = new StorageException("permission denied");
        Segment s = segment("salon", 45);
        service().submit(s);
        await().atMost(WAIT).until(() -> Files.notExists(s.path()));
        assertThat(nas.uploads).hasSize(1);
        assertThat(reachabilityEvents()).isEmpty();
    }

    // ------------------------------------------------------------------ file moves

    @Test
    void segmentMovedToTheSpoolDuringUploadIsRetriedFromItsNewLocation() throws IOException {
        Segment s = segment("salon", 45);
        nas.onUpload = (file, key, attempt) -> {
            if (attempt == 1) {
                store.moveToSpool(s.name());
                throw new StorageException("NoSuchFileException: " + file);
            }
        };
        service().submit(s);
        Path inSpool = spool.resolve("salon").resolve(s.name().fileName());
        await().atMost(WAIT).until(() -> Files.notExists(inSpool) && Files.notExists(s.path()));
        assertThat(nas.uploads).extracting(FakeStorage.Upload::file).containsExactly(s.path(), inSpool);
        assertThat(reachabilityEvents()).as("a moved file is not a storage failure").isEmpty();
    }

    @Test
    void segmentDeletedDuringUploadIsDropped() throws IOException {
        Segment s = segment("salon", 45);
        nas.onUpload = (file, key, attempt) -> {
            store.delete(s.name());
            throw new StorageException("gone");
        };
        UploadService svc = service();
        svc.submit(s);
        await().atMost(WAIT).until(() -> svc.pendingSegments() == 0);
        assertThat(nas.uploads).hasSize(1);
        assertThat(reachabilityEvents()).isEmpty();
    }

    @Test
    void segmentMissingLocallyIsDroppedWithoutUpload() {
        Segment ghost = new Segment(new SegmentName("salon", LocalDateTime.of(2026, 11, 29, 18, 45)),
                buffer.resolve("salon/salon_20261129_184500.mkv"));
        UploadService svc = service();
        svc.submit(ghost);
        await().atMost(WAIT).until(() -> svc.pendingSegments() == 0);
        assertThat(nas.uploads).isEmpty();
        assertThat(minio.uploads).isEmpty();
    }

    // ------------------------------------------------------------------ shutdown

    @Test
    void lifecycle() {
        UploadService svc = service();
        assertThat(svc.isRunning()).isTrue();
        assertThat(svc.getPhase()).isEqualTo(LifecyclePhases.UPLOAD);
        svc.stop();
        assertThat(svc.isRunning()).isFalse();
    }

    @Test
    void submissionsAfterStopAreIgnored() throws IOException {
        UploadService svc = service();
        svc.stop();
        Segment s = segment("salon", 45);
        svc.submit(s);
        assertThat(svc.pendingSegments()).isZero();
        assertThat(s.path()).exists();
        assertThat(nas.uploads).isEmpty();
    }

    @Test
    void stopGivesDelayedRetriesToReachableStoragesALastChance() throws IOException {
        Segment first = segment("salon", 45);
        Segment second = segment("salon", 46);
        nas.onUpload = (file, key, attempt) -> {
            if (key.equals(key(first)) && attempt == 1) {
                throw new StorageException("timeout");
            }
        };
        UploadService svc = service(Duration.ofHours(1), Duration.ofHours(1), Duration.ofSeconds(5));
        svc.submit(first);
        await().atMost(WAIT).until(() -> nas.uploadsOf(key(first)) == 1 && minio.uploads.size() == 1);
        svc.submit(second); // nas works again: reachable
        await().atMost(WAIT).until(() -> Files.notExists(second.path()));
        assertThat(first.path()).exists();

        svc.stop();

        assertThat(nas.uploadsOf(key(first))).isEqualTo(2);
        assertThat(first.path()).doesNotExist();
    }

    @Test
    void stopDropsDelayedRetriesToUnreachableStorages() throws IOException {
        nas.onUpload = (file, key, attempt) -> {
            throw new StorageException("connection refused");
        };
        Segment s = segment("salon", 45);
        UploadService svc = service(Duration.ofHours(1), Duration.ofHours(1), Duration.ofSeconds(5));
        svc.submit(s);
        await().atMost(WAIT).until(() -> nas.uploads.size() == 1 && store.isUploaded(s.name(), "minio"));
        long start = System.nanoTime();
        svc.stop();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        assertThat(nas.uploads).hasSize(1);
        assertThat(s.path()).as("left for the next start").exists();
        assertThat(svc.pendingSegments()).isZero();
    }

    @Test
    void failureDuringShutdownIsNotRetried() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        nas.onUpload = (file, key, attempt) -> {
            entered.countDown();
            block(release);
            throw new StorageException("broken pipe");
        };
        Segment s = segment("salon", 45);
        UploadService svc = service(Duration.ofHours(1), Duration.ofHours(1), Duration.ofSeconds(5));
        svc.submit(s);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        Thread stopper = Thread.ofVirtual().start(svc::stop);
        await().pollDelay(Duration.ofMillis(50)).until(() -> true);
        release.countDown();
        stopper.join(Duration.ofSeconds(5));
        assertThat(stopper.isAlive()).isFalse();
        assertThat(nas.uploads).hasSize(1);
        assertThat(s.path()).exists();
    }

    @Test
    void stopInterruptsUploadsAfterTheDrainTimeout() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        nas.onUpload = (file, key, attempt) -> {
            entered.countDown();
            try {
                Thread.sleep(Duration.ofMinutes(1));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new StorageException("interrupted");
            }
        };
        Segment s = segment("salon", 45);
        UploadService svc = service(Duration.ofMillis(10), Duration.ofMillis(10), Duration.ofMillis(200));
        svc.submit(s);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        long start = System.nanoTime();
        svc.stop();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(150), Duration.ofSeconds(3));
        assertThat(s.path()).exists();
        assertThat(store.isUploaded(s.name(), "nas")).isFalse();
    }

    private static void block(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}

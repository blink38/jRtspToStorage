package org.jrtsptostorage.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.jrtsptostorage.config.LifecyclePhases;
import org.jrtsptostorage.recording.RecordingStatus;
import org.jrtsptostorage.storage.LiveCapableStorage;
import org.jrtsptostorage.storage.StorageException;
import org.jrtsptostorage.storage.StorageRegistry;
import org.jrtsptostorage.testsupport.MutableClock;
import org.jrtsptostorage.testsupport.TestProps;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Drives {@link LiveSshStreamer#flush()} by hand (the internal scheduler uses a one-hour interval). */
class LiveSshStreamerTest {

    private static final int CHUNK = LiveSshStreamer.CHUNK_SIZE;
    private static final String KEY1 = "salon/2026/11/29/salon_20261129_184500.mkv";
    private static final String KEY2 = "salon/2026/11/29/salon_20261129_184600.mkv";

    @TempDir
    Path tmp;

    private final FakeStorage nas = new FakeStorage("nas", true);
    private final FakeStorage nas2 = new FakeStorage("nas2", true);
    private final AtomicReference<Path> active = new AtomicReference<>();
    private StorageRegistry registry;
    private RecordingStatus status;
    private LiveSshStreamer streamer;
    private Path dir;

    @BeforeEach
    void setUp() throws IOException {
        dir = Files.createDirectories(tmp.resolve("salon"));
        registry = mock(StorageRegistry.class);
        when(registry.liveStoragesForCamera("salon")).thenReturn(List.of(nas));
        when(registry.liveStoragesForCamera("entree")).thenReturn(List.of());
        status = mock(RecordingStatus.class);
        when(status.activeSegment("salon")).thenAnswer(inv -> Optional.ofNullable(active.get()));
        streamer = new LiveSshStreamer(
                TestProps.cameras(java.util.Map.of("salon", List.of("nas"), "entree", List.of("minio"))),
                registry, status, TestProps.upload(2, Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofHours(1)),
                MutableClock.at("2026-11-29T18:45:30"));
        streamer.start();
    }

    @AfterEach
    void tearDown() {
        streamer.stop();
    }

    private static byte[] bytes(int size, int seed) {
        byte[] b = new byte[size];
        for (int i = 0; i < size; i++) {
            b[i] = (byte) (i * 31 + seed);
        }
        return b;
    }

    private Path write(String name, byte[] content) throws IOException {
        return Files.write(dir.resolve(name), content, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    @Test
    void streamsTheActiveSegmentInChunks() throws IOException {
        byte[] content = bytes(2 * CHUNK + 1000, 1);
        active.set(write("salon_20261129_184500.mkv", content));
        streamer.flush();
        assertThat(nas.liveOffsets).containsExactly(0L, (long) CHUNK, 2L * CHUNK);
        assertThat(nas.liveFiles.get(KEY1).toByteArray()).isEqualTo(content);
    }

    @Test
    void sendsOnlyTheNewBytesOnTheNextFlush() throws IOException {
        byte[] first = bytes(1000, 1);
        active.set(write("salon_20261129_184500.mkv", first));
        streamer.flush();
        streamer.flush(); // nothing new
        assertThat(nas.liveCalls).hasValue(1);
        byte[] more = bytes(500, 2);
        write("salon_20261129_184500.mkv", more);
        streamer.flush();
        assertThat(nas.liveOffsets).containsExactly(0L, 1000L);
        assertThat(nas.liveFiles.get(KEY1).toByteArray()).isEqualTo(concat(first, more));
    }

    @Test
    void failedWriteIsRetriedFromTheLastConfirmedOffset() throws IOException {
        byte[] content = bytes(2 * CHUNK + 10, 3);
        active.set(write("salon_20261129_184500.mkv", content));
        nas.onLive = (key, offset, length, call) -> {
            if (call == 2) {
                throw new StorageException("Connection reset");
            }
        };
        streamer.flush();
        assertThat(nas.liveOffsets).containsExactly(0L);
        streamer.flush();
        assertThat(nas.liveOffsets).containsExactly(0L, (long) CHUNK, 2L * CHUNK);
        assertThat(nas.liveFiles.get(KEY1).toByteArray()).isEqualTo(content);
    }

    @Test
    void repeatedFailuresKeepRetrying() throws IOException {
        active.set(write("salon_20261129_184500.mkv", bytes(100, 4)));
        nas.onLive = (key, offset, length, call) -> {
            if (call <= 3) {
                throw new IllegalStateException("session closed");
            }
        };
        streamer.flush();
        streamer.flush();
        streamer.flush();
        assertThat(nas.liveOffsets).isEmpty();
        streamer.flush();
        assertThat(nas.liveOffsets).containsExactly(0L);
    }

    @Test
    void newActiveSegmentStartsAtOffsetZeroUnderItsOwnKey() throws IOException {
        byte[] a = bytes(700, 5);
        active.set(write("salon_20261129_184500.mkv", a));
        streamer.flush();
        byte[] b = bytes(300, 6);
        active.set(write("salon_20261129_184600.mkv", b));
        streamer.flush();
        assertThat(nas.liveFiles.get(KEY1).toByteArray()).isEqualTo(a);
        assertThat(nas.liveFiles.get(KEY2).toByteArray()).isEqualTo(b);
        assertThat(nas.liveOffsets).containsExactly(0L, 0L);
    }

    @Test
    void storagesHaveIndependentOffsets() throws IOException {
        when(registry.liveStoragesForCamera("salon")).thenReturn(List.of(nas, nas2));
        nas2.onLive = (key, offset, length, call) -> {
            if (call == 1) {
                throw new StorageException("down");
            }
        };
        byte[] first = bytes(100, 7);
        active.set(write("salon_20261129_184500.mkv", first));
        streamer.flush();
        assertThat(nas.liveOffsets).containsExactly(0L);
        assertThat(nas2.liveOffsets).isEmpty();
        byte[] more = bytes(50, 8);
        write("salon_20261129_184500.mkv", more);
        streamer.flush();
        assertThat(nas.liveOffsets).containsExactly(0L, 100L);
        assertThat(nas2.liveOffsets).containsExactly(0L);
        assertThat(nas2.liveFiles.get(KEY1).toByteArray()).isEqualTo(concat(first, more));
    }

    @Test
    void nothingToDoWithoutActiveSegment() {
        streamer.flush();
        assertThat(nas.liveCalls).hasValue(0);
    }

    @Test
    void activeSegmentWithInvalidNameIsIgnored() throws IOException {
        active.set(write("not-a-segment.mkv", bytes(10, 1)));
        streamer.flush();
        assertThat(nas.liveCalls).hasValue(0);
    }

    @Test
    void vanishedActiveSegmentIsIgnored() {
        active.set(dir.resolve("salon_20261129_184500.mkv"));
        streamer.flush();
        assertThat(nas.liveCalls).hasValue(0);
    }

    @Test
    void camerasWithoutLiveStorageAreSkipped() {
        streamer.flush();
        verify(status, never()).activeSegment("entree");
    }

    @Test
    void registryFailureOfOneCameraDoesNotStopTheOthers() throws IOException {
        when(registry.liveStoragesForCamera("entree")).thenThrow(new IllegalStateException("boom"));
        active.set(write("salon_20261129_184500.mkv", bytes(10, 1)));
        streamer.flush();
        assertThat(nas.liveCalls).hasValue(1);
    }

    @Test
    void notRunningMeansNoWrites() throws IOException {
        streamer.stop();
        active.set(write("salon_20261129_184500.mkv", bytes(10, 1)));
        streamer.flush();
        assertThat(nas.liveCalls).hasValue(0);
    }

    @Test
    void lifecycle() {
        assertThat(streamer.isRunning()).isTrue();
        assertThat(streamer.getPhase()).isEqualTo(LifecyclePhases.UPLOAD);
        streamer.start(); // idempotent
        streamer.stop();
        assertThat(streamer.isRunning()).isFalse();
        streamer.stop(); // idempotent
    }

    @Test
    void scheduledFlushRunsInTheBackground() throws IOException {
        streamer.stop();
        LiveSshStreamer fast = new LiveSshStreamer(TestProps.camera("salon", "nas"), registry, status,
                TestProps.upload(1, Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofMillis(10)),
                MutableClock.at("2026-11-29T18:45:30"));
        active.set(write("salon_20261129_184500.mkv", bytes(10, 1)));
        fast.start();
        try {
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> nas.liveCalls.get() == 1);
        } finally {
            fast.stop();
        }
    }

    @Test
    void liveCapableStorageContract() {
        assertThat(LiveCapableStorage.LIVE_SUFFIX).isEqualTo(".live");
    }
}

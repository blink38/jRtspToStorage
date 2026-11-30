package org.jrtsptostorage.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jrtsptostorage.config.RecoveryProperties;
import org.jrtsptostorage.spool.UploadStateStore;
import org.jrtsptostorage.storage.LiveCapableStorage;
import org.jrtsptostorage.storage.RemoteFile;
import org.jrtsptostorage.storage.StorageException;
import org.jrtsptostorage.storage.StorageRegistry;
import org.jrtsptostorage.storage.VideoStorage;
import org.jrtsptostorage.testsupport.MutableClock;
import org.jrtsptostorage.testsupport.TestProps;
import org.jrtsptostorage.util.SegmentName;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;

class LiveSegmentRecoveryTest {

    private static final String KEY = "salon/2026/11/29/salon_20261129_184500.mkv";
    private static final String FILE = "salon_20261129_184500.mkv";

    @TempDir
    Path tmp;

    private Path buffer;
    private Path spool;
    private Path workDir;
    private UploadStateStore store;
    private MutableClock clock;
    private LiveCapableStorage nas;
    private final List<VideoStorage> storages = new ArrayList<>();
    private FfmpegRemuxer remuxer;
    private final List<String> uploadedContent = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        buffer = tmp.resolve("buffer");
        spool = tmp.resolve("spool");
        workDir = spool.resolve(LiveSegmentRecovery.RECOVERY_DIR);
        store = new UploadStateStore(TestProps.buffer(buffer), TestProps.spool(spool));
        clock = MutableClock.at("2026-11-29T19:00:00");
        nas = mock(LiveCapableStorage.class);
        when(nas.name()).thenReturn("nas");
        when(nas.liveStreamingEnabled()).thenReturn(true);
        when(nas.listLive(any())).thenReturn(List.of(new RemoteFile(KEY, 1234, clock.instant().minusSeconds(600))));
        doAnswer(inv -> Files.writeString(inv.getArgument(1, Path.class), "live bytes"))
                .when(nas).downloadLive(anyString(), any());
        doAnswer(inv -> uploadedContent.add(Files.readString(inv.getArgument(0, Path.class))))
                .when(nas).upload(any(), anyString());
        storages.add(nas);
        remuxer = mock(FfmpegRemuxer.class);
        doAnswer(inv -> Files.writeString(inv.getArgument(1, Path.class), "indexed " + Files.readString(
                inv.getArgument(0, Path.class)))).when(remuxer).remux(any(), any());
    }

    private LiveSegmentRecovery recovery(boolean enabled, boolean onStartup) {
        StorageRegistry registry = mock(StorageRegistry.class);
        when(registry.all()).thenReturn(storages);
        RecoveryProperties props = new RecoveryProperties(
                new RecoveryProperties.LiveSegments(enabled, onStartup, "0 */15 * * * *", Duration.ofMinutes(3)));
        return new LiveSegmentRecovery(props, TestProps.spool(spool), registry, store, remuxer, clock);
    }

    private LiveSegmentRecovery recovery() {
        return recovery(true, true);
    }

    @Test
    void orphanIsDownloadedRemuxedUploadedThenDeleted() throws Exception {
        assertThat(recovery().run()).isEqualTo(1);
        InOrder order = inOrder(nas, remuxer);
        order.verify(nas).listLive(Instant.parse("2026-11-29T17:57:00Z"));
        order.verify(nas).exists(KEY);
        order.verify(nas).downloadLive(KEY, workDir.resolve(FILE + ".live"));
        order.verify(remuxer).remux(workDir.resolve(FILE + ".live"), workDir.resolve(FILE + ".recovered"));
        order.verify(nas).upload(workDir.resolve(FILE + ".recovered"), KEY);
        order.verify(nas).deleteLive(KEY);
        assertThat(uploadedContent).containsExactly("indexed live bytes");
        assertThat(workDir).isEmptyDirectory();
    }

    @Test
    void leftoverLiveWithExistingFinalFileIsJustDeleted() throws Exception {
        when(nas.exists(KEY)).thenReturn(true);
        assertThat(recovery().run()).isZero();
        verify(nas).deleteLive(KEY);
        verify(nas, never()).downloadLive(anyString(), any());
        verify(nas, never()).upload(any(), anyString());
        verifyNoInteractions(remuxer);
    }

    @Test
    void segmentStillPendingLocallyIsLeftToTheUploadService() throws Exception {
        Files.createDirectories(buffer.resolve("salon"));
        Files.write(buffer.resolve("salon").resolve(FILE), new byte[10]);
        assertThat(recovery().run()).isZero();
        verify(nas, never()).downloadLive(anyString(), any());
        verify(nas, never()).deleteLive(anyString());
        verifyNoInteractions(remuxer);
    }

    @Test
    void segmentPresentLocallyButAlreadyUploadedToThisStorageIsRepaired() throws Exception {
        Files.createDirectories(spool.resolve("salon"));
        Files.write(spool.resolve("salon").resolve(FILE), new byte[10]);
        store.markUploaded(SegmentName.parse(FILE).orElseThrow(), "nas");
        assertThat(recovery().run()).isEqualTo(1);
        verify(nas).deleteLive(KEY);
    }

    @Test
    void orphanWithUnparsableNameIsStillRepaired() throws Exception {
        when(nas.listLive(any())).thenReturn(List.of(new RemoteFile("salon/2026/11/29/odd.mkv", 1, Instant.EPOCH)));
        assertThat(recovery().run()).isEqualTo(1);
        verify(nas).upload(workDir.resolve("odd.mkv.recovered"), "salon/2026/11/29/odd.mkv");
    }

    @Test
    void remuxFailureKeepsTheLiveFile() throws Exception {
        doThrow(new IOException("ffmpeg remux produced no output")).when(remuxer).remux(any(), any());
        assertThat(recovery().run()).isZero();
        verify(nas, never()).upload(any(), anyString());
        verify(nas, never()).deleteLive(anyString());
        assertThat(workDir).isEmptyDirectory();
    }

    @Test
    void uploadFailureKeepsTheLiveFile() throws Exception {
        doThrow(new StorageException("disk full")).when(nas).upload(any(), anyString());
        assertThat(recovery().run()).isZero();
        verify(nas, never()).deleteLive(anyString());
        assertThat(workDir).isEmptyDirectory();
    }

    @Test
    void downloadFailureKeepsTheLiveFileAndContinuesWithTheNextOrphan() throws Exception {
        String key2 = "salon/2026/11/29/salon_20261129_184600.mkv";
        when(nas.listLive(any())).thenReturn(List.of(new RemoteFile(KEY, 1, Instant.EPOCH),
                new RemoteFile(key2, 1, Instant.EPOCH)));
        doThrow(new StorageException("read error")).when(nas).downloadLive(eq(KEY), any());
        assertThat(recovery().run()).isEqualTo(1);
        verify(nas, never()).deleteLive(KEY);
        verify(nas).deleteLive(key2);
    }

    @Test
    void interruptedRemuxStopsTheRun() throws Exception {
        doThrow(new InterruptedException()).when(remuxer).remux(any(), any());
        try {
            assertThat(recovery().run()).isZero();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        verify(nas, never()).deleteLive(anyString());
    }

    @Test
    void staleTemporaryFilesOfAnEarlierRunAreCleaned() throws Exception {
        Files.createDirectories(workDir);
        Files.writeString(workDir.resolve(FILE + ".live"), "stale");
        Files.writeString(workDir.resolve(FILE + ".recovered"), "stale");
        assertThat(recovery().run()).isEqualTo(1);
        assertThat(uploadedContent).containsExactly("indexed live bytes");
    }

    @Test
    void listingFailureSkipsTheStorageButNotTheOthers() throws Exception {
        LiveCapableStorage broken = mock(LiveCapableStorage.class);
        when(broken.name()).thenReturn("broken");
        when(broken.liveStreamingEnabled()).thenReturn(true);
        when(broken.listLive(any())).thenThrow(new StorageException("auth failed"));
        storages.addFirst(broken);
        assertThat(recovery().run()).isEqualTo(1);
    }

    @Test
    void storagesWithoutLiveStreamingAreSkipped() throws Exception {
        LiveCapableStorage disabled = mock(LiveCapableStorage.class);
        when(disabled.liveStreamingEnabled()).thenReturn(false);
        VideoStorage plain = mock(VideoStorage.class);
        storages.clear();
        storages.add(disabled);
        storages.add(plain);
        assertThat(recovery().run()).isZero();
        verify(disabled, never()).listLive(any());
        verifyNoInteractions(plain);
    }

    @Test
    void noOrphanNothingToDo() throws Exception {
        when(nas.listLive(any())).thenReturn(List.of());
        assertThat(recovery().run()).isZero();
        verify(nas, never()).exists(anyString());
    }

    @Test
    void runsNeverOverlap() throws Exception {
        CountDownLatch inList = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(nas.listLive(any())).thenAnswer(inv -> {
            inList.countDown();
            release.await(5, TimeUnit.SECONDS);
            return List.of();
        });
        LiveSegmentRecovery recovery = recovery();
        Thread first = Thread.ofVirtual().start(recovery::run);
        assertThat(inList.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(recovery.run()).isEqualTo(-1);
        release.countDown();
        first.join(Duration.ofSeconds(5));
        assertThat(recovery.run()).isZero();
    }

    @Test
    void scheduledRunOnlyWhenEnabled() throws Exception {
        recovery(false, true).scheduledRun();
        recovery(false, true).onApplicationReady();
        verify(nas, never()).listLive(any());
        recovery(true, true).scheduledRun();
        verify(nas).deleteLive(KEY);
    }

    @Test
    void startupRunInTheBackgroundWhenEnabled() throws Exception {
        recovery(true, false).onApplicationReady();
        verify(nas, never()).listLive(any());
        recovery(true, true).onApplicationReady();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> verify(nas).deleteLive(KEY));
    }

    @Test
    void unexpectedFailureOfAScheduledRunIsContained() throws Exception {
        StorageRegistry registry = mock(StorageRegistry.class);
        when(registry.all()).thenThrow(new IllegalStateException("registry closed"));
        LiveSegmentRecovery recovery = new LiveSegmentRecovery(new RecoveryProperties(
                new RecoveryProperties.LiveSegments(true, true, "x", Duration.ofMinutes(3))),
                TestProps.spool(spool), registry, store, remuxer, clock);
        recovery.scheduledRun();
    }
}

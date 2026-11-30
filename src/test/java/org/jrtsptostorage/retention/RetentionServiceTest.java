package org.jrtsptostorage.retention;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jrtsptostorage.config.RetentionProperties;
import org.jrtsptostorage.config.StorageProperties;
import org.jrtsptostorage.config.StorageProperties.StorageConfig;
import org.jrtsptostorage.event.RetentionFailedEvent;
import org.jrtsptostorage.storage.StorageException;
import org.jrtsptostorage.storage.StorageRegistry;
import org.jrtsptostorage.storage.VideoStorage;
import org.jrtsptostorage.testsupport.MutableClock;
import org.jrtsptostorage.testsupport.TestProps;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RetentionServiceTest {

    private MutableClock clock;
    private final List<VideoStorage> storages = new ArrayList<>();
    private final Map<String, StorageConfig> configs = new LinkedHashMap<>();
    private final List<Object> events = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        clock = MutableClock.at("2026-03-01T03:30:00");
    }

    private VideoStorage storage(String name, Integer retentionDays) throws StorageException {
        return storage(name, retentionDays, true);
    }

    private VideoStorage storage(String name, Integer retentionDays, boolean configured) throws StorageException {
        VideoStorage s = mock(VideoStorage.class);
        when(s.name()).thenReturn(name);
        when(s.deleteOlderThan(any())).thenReturn(3);
        storages.add(s);
        if (configured) {
            configs.put(name, TestProps.withRetention(TestProps.minio(), retentionDays));
        }
        return s;
    }

    private RetentionService service(int defaultDays) {
        StorageRegistry registry = mock(StorageRegistry.class);
        when(registry.all()).thenReturn(storages);
        return new RetentionService(registry, new StorageProperties(configs),
                new RetentionProperties("0 30 3 * * *", defaultDays), clock, events::add);
    }

    @Test
    void cutoffUsesPerStorageOrDefaultRetention() throws StorageException {
        VideoStorage nas = storage("nas", null);
        VideoStorage minio = storage("minio", 15);
        Map<String, Integer> result = service(30).purgeAll();
        verify(nas).deleteOlderThan(LocalDate.of(2026, 1, 30));
        verify(minio).deleteOlderThan(LocalDate.of(2026, 2, 14));
        assertThat(result).containsExactly(Map.entry("nas", 3), Map.entry("minio", 3));
        assertThat(events).isEmpty();
    }

    @Test
    void storageMissingFromTheConfigurationUsesTheDefault() throws StorageException {
        VideoStorage ghost = storage("ghost", null, false);
        service(7).purgeAll();
        verify(ghost).deleteOlderThan(LocalDate.of(2026, 2, 22));
    }

    @ParameterizedTest
    @CsvSource({
            "2026-01-05T10:00:00, 10, 2025-12-26",
            "2026-03-31T12:00:00, 30, 2026-03-01",
            "2028-03-01T12:00:00, 1, 2028-02-29",
            "2027-03-01T12:00:00, 1, 2027-02-28",
            "2026-01-01T00:00:00, 1, 2025-12-31",
            "2026-11-29T18:45:00, 365, 2025-11-29"})
    void cutoffAcrossMonthAndYearBoundaries(String now, int days, LocalDate expected) throws StorageException {
        clock.setLocal(now);
        VideoStorage nas = storage("nas", days);
        service(30).purgeAll();
        verify(nas).deleteOlderThan(expected);
    }

    @Test
    void todayIsTheParisDateNotTheUtcDate() throws StorageException {
        clock.setLocal("2026-03-01T00:30:00"); // still 28 February in UTC
        VideoStorage nas = storage("nas", 1);
        service(30).purgeAll();
        verify(nas).deleteOlderThan(LocalDate.of(2026, 2, 28));
    }

    @Test
    void failureOnOneStoragePublishesAnEventAndContinues() throws StorageException {
        VideoStorage broken = storage("broken", null);
        when(broken.deleteOlderThan(any()))
                .thenThrow(new StorageException("cannot list rtsp://admin:secret@192.168.0.94/x"));
        VideoStorage ok = storage("ok", null);
        Map<String, Integer> result = service(30).purgeAll();
        verify(ok).deleteOlderThan(LocalDate.of(2026, 1, 30));
        assertThat(result).containsOnlyKeys("ok");
        assertThat(events).containsExactly(new RetentionFailedEvent("broken",
                "cannot list rtsp://admin:***@192.168.0.94/x", clock.instant()));
    }

    @Test
    void failureWithoutMessageIsDescribedByItsType() throws StorageException {
        VideoStorage broken = storage("broken", null);
        when(broken.deleteOlderThan(any())).thenThrow(new IllegalStateException());
        service(30).purgeAll();
        assertThat(events).singleElement().isInstanceOfSatisfying(RetentionFailedEvent.class,
                e -> assertThat(e.error()).isEqualTo("java.lang.IllegalStateException"));
    }

    @Test
    void runsNeverOverlap() throws Exception {
        VideoStorage slow = storage("slow", null);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(slow.deleteOlderThan(any())).thenAnswer(inv -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return 1;
        });
        RetentionService service = service(30);
        Thread first = Thread.ofVirtual().start(service::scheduledRun);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(service.purgeAll()).isEmpty();
        release.countDown();
        first.join(Duration.ofSeconds(5));
        assertThat(service.purgeAll()).containsEntry("slow", 1);
    }

    @Test
    void startupRunHappensInTheBackground() throws StorageException {
        VideoStorage nas = storage("nas", null);
        service(30).onApplicationReady();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> verify(nas).deleteOlderThan(any()));
    }

    @Test
    void noStorageNoWork() {
        assertThat(service(30).purgeAll()).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void retentionDoesNotTouchUnrelatedStorages() throws StorageException {
        VideoStorage nas = storage("nas", 30);
        service(30).purgeAll();
        verify(nas, never()).upload(any(Path.class), any());
    }
}

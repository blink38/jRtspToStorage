package org.jrtsptostorage.alerting;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;
import org.jrtsptostorage.config.AlertingProperties;
import org.jrtsptostorage.event.CameraStateChangedEvent;
import org.jrtsptostorage.event.RetentionFailedEvent;
import org.jrtsptostorage.event.SegmentsDroppedEvent;
import org.jrtsptostorage.event.SpoolUsageEvent;
import org.jrtsptostorage.event.StorageReachabilityChangedEvent;
import org.jrtsptostorage.recording.CameraState;
import org.jrtsptostorage.testsupport.MutableClock;
import org.jrtsptostorage.testsupport.TestProps;
import org.junit.jupiter.api.Test;

class AlertServiceTest {

    private final MutableClock clock = MutableClock.at("2026-11-29T18:45:00");
    private final List<Alert> sent = new CopyOnWriteArrayList<>();

    private AlertService service(AlertingProperties props) {
        return new AlertService(props, TestProps.cameras(Map.of("salon", List.of("nas"))),
                new AlertThrottler(props, clock), sent::add, clock);
    }

    private AlertService service() {
        return service(TestProps.alerting());
    }

    private CameraStateChangedEvent camera(CameraState state, String error) {
        return new CameraStateChangedEvent("salon", state, error, clock.instant());
    }

    private StorageReachabilityChangedEvent storage(boolean reachable, String error) {
        return new StorageReachabilityChangedEvent("nas", reachable, error, clock.instant());
    }

    private List<AlertType> types() {
        return sent.stream().map(Alert::type).toList();
    }

    // ------------------------------------------------------------------ daemon

    @Test
    void startupAlertListsCameras() {
        service().onApplicationReady();
        assertThat(sent).singleElement().satisfies(a -> {
            assertThat(a.type()).isEqualTo(AlertType.DAEMON_STARTED);
            assertThat(a.subject()).isNull();
            assertThat(a.title()).isEqualTo("Démarrage de jRtspToStorage");
            assertThat(a.details()).contains("Caméras surveillées : salon.");
            assertThat(a.at()).isEqualTo(clock.instant());
        });
    }

    @Test
    void noStartupAlertWhenDisabled() {
        service(TestProps.alerting(true, true, false)).onApplicationReady();
        assertThat(sent).isEmpty();
    }

    // ------------------------------------------------------------------ cameras

    @Test
    void cameraOfflineThenRecovered() {
        AlertService service = service();
        service.onCameraStateChanged(camera(CameraState.RECONNECTING, "refused"));
        assertThat(sent).isEmpty();
        service.onCameraStateChanged(camera(CameraState.OFFLINE, "rtsp://admin:***@h: Connection refused"));
        assertThat(sent).singleElement().satisfies(a -> {
            assertThat(a.type()).isEqualTo(AlertType.CAMERA_OFFLINE);
            assertThat(a.subject()).isEqualTo("salon");
            assertThat(a.title()).isEqualTo("Caméra salon hors ligne depuis 5 min");
            assertThat(a.lastError()).isEqualTo("rtsp://admin:***@h: Connection refused");
        });
        service.onCameraStateChanged(camera(CameraState.RECORDING, null));
        assertThat(types()).containsExactly(AlertType.CAMERA_OFFLINE, AlertType.CAMERA_RECOVERED);
        assertThat(sent.get(1).title()).isEqualTo("Caméra salon de nouveau en ligne");
    }

    @Test
    void recordingWithoutPriorOfflineAlertSendsNothing() {
        AlertService service = service();
        service.onCameraStateChanged(camera(CameraState.RECORDING, null));
        service.onCameraStateChanged(camera(CameraState.RECONNECTING, "x"));
        service.onCameraStateChanged(camera(CameraState.RECORDING, null));
        assertThat(sent).isEmpty();
    }

    @Test
    void noRecoveryAlertWhenSendRecoveryIsFalse() {
        AlertService service = service(TestProps.alerting(true, false, true));
        service.onCameraStateChanged(camera(CameraState.OFFLINE, null));
        service.onCameraStateChanged(camera(CameraState.RECORDING, null));
        assertThat(types()).containsExactly(AlertType.CAMERA_OFFLINE);
        // the camera is no longer considered alerted
        service.onCameraStateChanged(camera(CameraState.RECORDING, null));
        assertThat(types()).containsExactly(AlertType.CAMERA_OFFLINE);
    }

    @Test
    void repeatedOfflineIsThrottledButReportedAgainAfterARecovery() {
        AlertService service = service();
        service.onCameraStateChanged(camera(CameraState.OFFLINE, null));
        service.onCameraStateChanged(camera(CameraState.OFFLINE, null));
        assertThat(types()).containsExactly(AlertType.CAMERA_OFFLINE);
        service.onCameraStateChanged(camera(CameraState.RECORDING, null));
        clock.advance(Duration.ofMinutes(10));
        service.onCameraStateChanged(camera(CameraState.OFFLINE, null));
        assertThat(types()).containsExactly(AlertType.CAMERA_OFFLINE, AlertType.CAMERA_RECOVERED,
                AlertType.CAMERA_OFFLINE);
    }

    @Test
    void throttledOfflineDoesNotProduceARecoveryAlert() {
        AlertingProperties props = TestProps.alerting();
        AlertThrottler throttler = new AlertThrottler(props, clock);
        AlertService service = new AlertService(props, TestProps.camera("salon", "nas"), throttler, sent::add, clock);
        throttler.tryAcquire(AlertType.CAMERA_OFFLINE, "salon"); // an earlier alert, within the repeat interval
        service.onCameraStateChanged(camera(CameraState.OFFLINE, null));
        service.onCameraStateChanged(camera(CameraState.RECORDING, null));
        assertThat(sent).isEmpty();
    }

    // ------------------------------------------------------------------ storages

    @Test
    void storageUnreachableOnlyAfterTheConfiguredDelayThenRecovered() {
        AlertService service = service();
        Instant since = clock.instant();
        service.onStorageReachabilityChanged(storage(false, "Connection refused"));
        service.checkStorageOutages();
        clock.advance(Duration.ofMinutes(14));
        service.onStorageReachabilityChanged(storage(false, "Auth failed"));
        service.checkStorageOutages();
        assertThat(sent).isEmpty();

        clock.advance(Duration.ofMinutes(1));
        service.checkStorageOutages();
        assertThat(sent).singleElement().satisfies(a -> {
            assertThat(a.type()).isEqualTo(AlertType.STORAGE_UNREACHABLE);
            assertThat(a.subject()).isEqualTo("nas");
            assertThat(a.title()).isEqualTo("Stockage nas injoignable depuis 15 min");
            assertThat(a.lastError()).isEqualTo("Auth failed");
        });

        clock.advance(Duration.ofMinutes(30));
        service.checkStorageOutages();
        assertThat(sent).as("throttled").hasSize(1);

        clock.advance(Duration.ofMinutes(15));
        service.onStorageReachabilityChanged(storage(true, null));
        assertThat(types()).containsExactly(AlertType.STORAGE_UNREACHABLE, AlertType.STORAGE_RECOVERED);
        assertThat(sent.get(1).title()).isEqualTo("Stockage nas de nouveau joignable");
        assertThat(sent.get(1).details()).contains("après 1 h d'indisponibilité");
        assertThat(Duration.between(since, clock.instant())).isEqualTo(Duration.ofHours(1));

        service.checkStorageOutages();
        assertThat(sent).hasSize(2);
    }

    @Test
    void shortOutageSendsNothing() {
        AlertService service = service();
        service.onStorageReachabilityChanged(storage(false, "timeout"));
        clock.advance(Duration.ofMinutes(5));
        service.checkStorageOutages();
        service.onStorageReachabilityChanged(storage(true, null));
        clock.advance(Duration.ofHours(1));
        service.checkStorageOutages();
        assertThat(sent).isEmpty();
    }

    @Test
    void unreachableAlertRepeatedAfterTheRepeatInterval() {
        AlertService service = service();
        service.onStorageReachabilityChanged(storage(false, "timeout"));
        clock.advance(Duration.ofMinutes(15));
        service.checkStorageOutages();
        clock.advance(Duration.ofHours(6));
        service.checkStorageOutages();
        assertThat(types()).containsExactly(AlertType.STORAGE_UNREACHABLE, AlertType.STORAGE_UNREACHABLE);
        assertThat(sent.get(1).title()).isEqualTo("Stockage nas injoignable depuis 6 h 15 min");
    }

    @Test
    void noStorageRecoveryAlertWhenSendRecoveryIsFalse() {
        AlertService service = service(TestProps.alerting(true, false, true));
        service.onStorageReachabilityChanged(storage(false, "timeout"));
        clock.advance(Duration.ofMinutes(20));
        service.checkStorageOutages();
        service.onStorageReachabilityChanged(storage(true, null));
        assertThat(types()).containsExactly(AlertType.STORAGE_UNREACHABLE);
    }

    // ------------------------------------------------------------------ spool / retention

    @Test
    void spoolNearlyFullFromTheWarningThreshold() {
        AlertService service = service();
        service.onSpoolUsage(new SpoolUsageEvent(79, 100, clock.instant()));
        assertThat(sent).isEmpty();
        service.onSpoolUsage(new SpoolUsageEvent(80, 100, clock.instant()));
        assertThat(sent).singleElement().satisfies(a -> {
            assertThat(a.type()).isEqualTo(AlertType.SPOOL_NEARLY_FULL);
            assertThat(a.subject()).isEqualTo(AlertService.SPOOL_SUBJECT);
            assertThat(a.title()).isEqualTo("Spool disque rempli à 80 %");
            assertThat(a.details()).contains("80 o sur 100 o", "seuil d'alerte : 80 %");
        });
        service.onSpoolUsage(new SpoolUsageEvent(95, 100, clock.instant()));
        assertThat(sent).as("throttled").hasSize(1);
        clock.advance(Duration.ofHours(6));
        service.onSpoolUsage(new SpoolUsageEvent(95, 100, clock.instant()));
        assertThat(sent).hasSize(2);
    }

    @Test
    void segmentsDroppedListsTheSegments() {
        service().onSegmentsDropped(new SegmentsDroppedEvent(List.of("salon_20261129_184500.mkv"), 7_800_000,
                clock.instant()));
        assertThat(sent).singleElement().satisfies(a -> {
            assertThat(a.type()).isEqualTo(AlertType.SEGMENTS_DROPPED);
            assertThat(a.title()).isEqualTo("1 segment non envoyé supprimé (spool plein)");
            assertThat(a.details()).contains(" - salon_20261129_184500.mkv", "7,4 Mo libérés");
        });
    }

    @Test
    void segmentsDroppedTruncatesLongLists() {
        List<String> names = IntStream.range(0, 25).mapToObj(i -> "salon_20261129_18%02d00.mkv".formatted(i)).toList();
        AlertService service = service();
        service.onSegmentsDropped(new SegmentsDroppedEvent(names, 1, clock.instant()));
        Alert a = sent.get(0);
        assertThat(a.title()).isEqualTo("25 segments non envoyés supprimés (spool plein)");
        assertThat(a.details()).contains("salon_20261129_181900.mkv", " - … et 5 autres")
                .doesNotContain("salon_20261129_182000.mkv");
        service.onSegmentsDropped(new SegmentsDroppedEvent(names, 1, clock.instant()));
        assertThat(sent).as("throttled").hasSize(1);
    }

    @Test
    void retentionFailed() {
        service().onRetentionFailed(new RetentionFailedEvent("nas", "Permission denied", clock.instant()));
        assertThat(sent).singleElement().satisfies(a -> {
            assertThat(a.type()).isEqualTo(AlertType.RETENTION_FAILED);
            assertThat(a.subject()).isEqualTo("nas");
            assertThat(a.title()).isEqualTo("Échec de la rétention sur le stockage nas");
            assertThat(a.lastError()).isEqualTo("Permission denied");
        });
    }

    // ------------------------------------------------------------------ disabled

    @Test
    void disabledAlertingSendsNothing() {
        AlertService service = service(TestProps.alerting(false, true, true));
        service.onApplicationReady();
        service.onCameraStateChanged(camera(CameraState.OFFLINE, null));
        service.onCameraStateChanged(camera(CameraState.RECORDING, null));
        service.onStorageReachabilityChanged(storage(false, "x"));
        clock.advance(Duration.ofHours(1));
        service.checkStorageOutages();
        service.onStorageReachabilityChanged(storage(true, null));
        service.onSpoolUsage(new SpoolUsageEvent(100, 100, clock.instant()));
        service.onSegmentsDropped(new SegmentsDroppedEvent(List.of("a"), 1, clock.instant()));
        service.onRetentionFailed(new RetentionFailedEvent("nas", "x", clock.instant()));
        assertThat(sent).isEmpty();
    }

    @Test
    void everyAlertTypeIsProduced() {
        AlertService service = service();
        service.onApplicationReady();
        service.onCameraStateChanged(camera(CameraState.OFFLINE, null));
        service.onCameraStateChanged(camera(CameraState.RECORDING, null));
        service.onStorageReachabilityChanged(storage(false, "x"));
        clock.advance(Duration.ofHours(1));
        service.checkStorageOutages();
        service.onStorageReachabilityChanged(storage(true, null));
        service.onSpoolUsage(new SpoolUsageEvent(100, 100, clock.instant()));
        service.onSegmentsDropped(new SegmentsDroppedEvent(List.of("a"), 1, clock.instant()));
        service.onRetentionFailed(new RetentionFailedEvent("nas", "x", clock.instant()));
        assertThat(types()).containsExactlyInAnyOrder(AlertType.values());
    }
}

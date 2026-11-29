package org.jrtsptostorage.alerting;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.jrtsptostorage.config.AlertingProperties;
import org.jrtsptostorage.config.CameraProperties;
import org.jrtsptostorage.event.CameraStateChangedEvent;
import org.jrtsptostorage.event.RetentionFailedEvent;
import org.jrtsptostorage.event.SegmentsDroppedEvent;
import org.jrtsptostorage.event.SpoolUsageEvent;
import org.jrtsptostorage.event.StorageReachabilityChangedEvent;
import org.jrtsptostorage.recording.CameraState;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;

/**
 * Turns application events into e-mail alerts (spec §10), applying the delays of {@code alerting.*} and the
 * anti-spam of {@link AlertThrottler}. Nothing is sent when {@code alerting.enabled} is false. Event handlers only
 * update state and queue alerts: delivery is asynchronous and never affects the publisher.
 */
@Log4j2
@Component
@RequiredArgsConstructor
public class AlertService {

    static final String SPOOL_SUBJECT = "spool";
    private static final int MAX_LISTED_SEGMENTS = 20;

    private final AlertingProperties properties;
    private final CameraProperties cameras;
    private final AlertThrottler throttler;
    private final AlertNotifier notifier;
    private final Clock clock;

    /** Cameras for which CAMERA_OFFLINE was sent and no recovery seen yet. */
    private final Set<String> offlineAlerted = ConcurrentHashMap.newKeySet();
    /** Storages currently failing, with the start of the outage. */
    private final Map<String, Outage> outages = new ConcurrentHashMap<>();

    // ------------------------------------------------------------------ daemon

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (properties.sendStartup()) {
            send(AlertType.DAEMON_STARTED, null, "Démarrage de jRtspToStorage",
                    "Le service jRtspToStorage vient de démarrer (redémarrage de la machine, coupure de courant "
                            + "ou relance du service).\nCaméras surveillées : "
                            + String.join(", ", cameras.flux().keySet()) + ".",
                    null);
        }
    }

    // ------------------------------------------------------------------ cameras

    @EventListener
    public void onCameraStateChanged(CameraStateChangedEvent event) {
        String camera = event.camera();
        if (event.state() == CameraState.OFFLINE) {
            String since = AlertTexts.duration(properties.cameraOfflineAfter());
            boolean sent = send(AlertType.CAMERA_OFFLINE, camera, "Caméra " + camera + " hors ligne depuis " + since,
                    "La caméra " + camera + " n'enregistre plus depuis au moins " + since
                            + ". Le démon tente de se reconnecter en continu.",
                    event.lastError());
            if (sent) {
                offlineAlerted.add(camera);
            }
        } else if (event.state() == CameraState.RECORDING && offlineAlerted.remove(camera)
                && properties.sendRecovery()) {
            send(AlertType.CAMERA_RECOVERED, camera, "Caméra " + camera + " de nouveau en ligne",
                    "La caméra " + camera + " enregistre à nouveau.", null);
        }
    }

    // ------------------------------------------------------------------ storages

    @EventListener
    public void onStorageReachabilityChanged(StorageReachabilityChangedEvent event) {
        String storage = event.storage();
        if (!event.reachable()) {
            outages.compute(storage, (k, outage) -> outage == null
                    ? new Outage(event.at(), event.lastError(), false)
                    : outage.withError(event.lastError()));
            return;
        }
        Outage outage = outages.remove(storage);
        if (outage != null && outage.alerted() && properties.sendRecovery()) {
            Duration lasted = Duration.between(outage.since(), event.at());
            send(AlertType.STORAGE_RECOVERED, storage, "Stockage " + storage + " de nouveau joignable",
                    "Le stockage " + storage + " fonctionne à nouveau après " + AlertTexts.duration(lasted)
                            + " d'indisponibilité. Les segments en attente vont être envoyés.",
                    null);
        }
    }

    /** Sends STORAGE_UNREACHABLE once a storage has been failing for {@code storage-unreachable-after}. */
    @Scheduled(initialDelayString = "PT30S", fixedDelayString = "PT30S")
    public void checkStorageOutages() {
        Instant now = clock.instant();
        outages.forEach((storage, outage) -> {
            Duration down = Duration.between(outage.since(), now);
            if (down.compareTo(properties.storageUnreachableAfter()) < 0) {
                return;
            }
            boolean sent = send(AlertType.STORAGE_UNREACHABLE, storage,
                    "Stockage " + storage + " injoignable depuis " + AlertTexts.duration(down),
                    "Les envois vers le stockage " + storage + " échouent depuis " + AlertTexts.duration(down)
                            + ". Les segments sont conservés localement (tampon puis spool disque) et seront "
                            + "envoyés dès son retour.",
                    outage.lastError());
            if (sent) {
                outages.computeIfPresent(storage, (k, o) -> o.since().equals(outage.since()) ? o.markAlerted() : o);
            }
        });
    }

    // ------------------------------------------------------------------ spool / retention

    @EventListener
    public void onSpoolUsage(SpoolUsageEvent event) {
        int percent = event.usagePercent();
        if (percent < properties.spoolUsageWarning()) {
            return;
        }
        send(AlertType.SPOOL_NEARLY_FULL, SPOOL_SUBJECT, "Spool disque rempli à " + percent + " %",
                "Le spool disque de secours occupe " + AlertTexts.size(event.usedBytes()) + " sur "
                        + AlertTexts.size(event.maxBytes()) + " (seuil d'alerte : " + properties.spoolUsageWarning()
                        + " %). Au-delà de 100 %, les segments non envoyés les plus anciens seront supprimés.",
                null);
    }

    @EventListener
    public void onSegmentsDropped(SegmentsDroppedEvent event) {
        List<String> names = event.segmentNames();
        String count = AlertTexts.plural(names.size(), "segment non envoyé supprimé", "segments non envoyés supprimés");
        StringBuilder details = new StringBuilder("Le spool disque a dépassé sa taille maximale : ")
                .append(count).append(" (").append(AlertTexts.size(event.freedBytes()))
                .append(" libérés) pour conserver les images les plus récentes.\n");
        names.stream().limit(MAX_LISTED_SEGMENTS).forEach(n -> details.append(" - ").append(n).append('\n'));
        if (names.size() > MAX_LISTED_SEGMENTS) {
            details.append(" - … et ").append(names.size() - MAX_LISTED_SEGMENTS).append(" autres\n");
        }
        if (!send(AlertType.SEGMENTS_DROPPED, SPOOL_SUBJECT, count + " (spool plein)", details.toString(), null)) {
            log.warn("{} (alert throttled)", count);
        }
    }

    @EventListener
    public void onRetentionFailed(RetentionFailedEvent event) {
        send(AlertType.RETENTION_FAILED, event.storage(),
                "Échec de la rétention sur le stockage " + event.storage(),
                "La suppression des anciens enregistrements du stockage " + event.storage()
                        + " a échoué. Elle sera retentée à la prochaine exécution planifiée.",
                event.error());
    }

    // ------------------------------------------------------------------ helpers

    /** Queues the alert unless alerting is disabled or throttled. Returns true if it was queued. */
    private boolean send(AlertType type, String subject, String title, String details, String lastError) {
        if (!properties.enabled()) {
            log.debug("Alerting disabled, {} not sent: {}", type, title);
            return false;
        }
        if (!throttler.tryAcquire(type, subject)) {
            log.debug("Alert {} for {} throttled", type, subject);
            return false;
        }
        notifier.notify(new Alert(type, subject, title, details, lastError, clock.instant()));
        return true;
    }

    /** A storage outage: start, last masked error, whether STORAGE_UNREACHABLE was sent. */
    record Outage(Instant since, String lastError, boolean alerted) {

        Outage withError(String error) {
            return new Outage(since, error, alerted);
        }

        Outage markAlerted() {
            return new Outage(since, lastError, true);
        }
    }
}

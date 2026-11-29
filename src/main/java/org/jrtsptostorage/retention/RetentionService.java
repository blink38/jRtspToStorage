package org.jrtsptostorage.retention;

import java.time.Clock;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.jrtsptostorage.config.RetentionProperties;
import org.jrtsptostorage.config.StorageProperties;
import org.jrtsptostorage.config.StorageProperties.StorageConfig;
import org.jrtsptostorage.event.RetentionFailedEvent;
import org.jrtsptostorage.storage.StorageRegistry;
import org.jrtsptostorage.storage.VideoStorage;
import org.jrtsptostorage.util.RtspUrls;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes, on every storage, the days older than its retention ({@code retention.cron} + once at startup).
 * A failing storage is reported ({@link RetentionFailedEvent}) and does not stop the others. Runs never overlap.
 */
@Log4j2
@Component
@RequiredArgsConstructor
public class RetentionService {

    private final StorageRegistry registry;
    private final StorageProperties storageProperties;
    private final RetentionProperties retention;
    private final Clock clock;
    private final ApplicationEventPublisher events;
    private final ReentrantLock running = new ReentrantLock();

    @Scheduled(cron = "${retention.cron}")
    public void scheduledRun() {
        purgeAll();
    }

    /** Startup run, in the background so that it never delays the daemon start. */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        Thread.ofVirtual().name("retention-startup").start(this::purgeAll);
    }

    /**
     * Purges every storage. Returns the number of deleted items per storage that succeeded; empty if another
     * run is in progress.
     */
    public Map<String, Integer> purgeAll() {
        if (!running.tryLock()) {
            log.info("Retention already running, skipped");
            return Map.of();
        }
        try {
            Map<String, Integer> deleted = new LinkedHashMap<>();
            for (VideoStorage storage : registry.all()) {
                purge(storage).ifPresent(n -> deleted.put(storage.name(), n));
            }
            return deleted;
        } finally {
            running.unlock();
        }
    }

    private Optional<Integer> purge(VideoStorage storage) {
        String name = storage.name();
        StorageConfig config = storageProperties.storages().get(name);
        int days = config != null
                ? config.effectiveRetentionDays(retention.defaultRetentionDays())
                : retention.defaultRetentionDays();
        LocalDate cutoff = LocalDate.now(clock).minusDays(days);
        try {
            int n = storage.deleteOlderThan(cutoff);
            log.info("Retention {}: {} item(s) older than {} deleted (retention {} days)", name, n, cutoff, days);
            return Optional.of(n);
        } catch (Exception e) {
            String error = RtspUrls.mask(e.getMessage() != null ? e.getMessage() : e.toString());
            log.error("Retention failed on storage {}: {}", name, error);
            events.publishEvent(new RetentionFailedEvent(name, error, clock.instant()));
            return Optional.empty();
        }
    }
}

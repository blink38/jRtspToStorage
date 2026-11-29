package org.jrtsptostorage.upload;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.jrtsptostorage.event.StorageReachabilityChangedEvent;
import org.jrtsptostorage.util.RtspUrls;
import org.springframework.context.ApplicationEventPublisher;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;

/**
 * Tracks per-storage upload outcomes and publishes {@link StorageReachabilityChangedEvent} on transitions only
 * (first failure after a success, first success after a failure). The unknown initial state is "reachable".
 */
@Log4j2
@RequiredArgsConstructor
class StorageReachabilityTracker {

    private final ApplicationEventPublisher publisher;
    private final Clock clock;
    private final Map<String, Boolean> reachable = new ConcurrentHashMap<>();

    void success(String storage) {
        update(storage, true, null);
    }

    void failure(String storage, String error) {
        update(storage, false, RtspUrls.mask(error));
    }

    boolean isReachable(String storage) {
        return reachable.getOrDefault(storage, true);
    }

    private void update(String storage, boolean ok, String maskedError) {
        Boolean previous = reachable.put(storage, ok);
        boolean wasReachable = previous == null || previous;
        if (wasReachable != ok) {
            if (ok) {
                log.info("Storage {} reachable again", storage);
            } else {
                log.warn("Storage {} unreachable: {}", storage, maskedError);
            }
            publisher.publishEvent(new StorageReachabilityChangedEvent(storage, ok, maskedError, clock.instant()));
        }
    }
}

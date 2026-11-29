package org.jrtsptostorage.alerting;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.jrtsptostorage.config.AlertingProperties;
import org.springframework.stereotype.Component;

/**
 * Anti-spam: the same alert (type + camera/storage) is not sent again before {@code alerting.repeat-interval}.
 *
 * <p>Recovery alerts ({@code CAMERA_RECOVERED}, {@code STORAGE_RECOVERED}) are never throttled: they are only
 * raised after their problem alert was actually sent, so they cannot outnumber it, and throttling them could
 * leave the owner believing a camera is still down. Granting one resets the throttle of the matching problem
 * alert, so the next outage is reported immediately.
 */
@Component
public class AlertThrottler {

    private final Clock clock;
    private final Duration repeatInterval;
    private final Map<Key, Instant> lastSent = new ConcurrentHashMap<>();

    public AlertThrottler(AlertingProperties properties, Clock clock) {
        this.clock = clock;
        this.repeatInterval = properties.repeatInterval();
    }

    /** Returns true (and records the send) if the alert may be sent now. {@code subject} may be null. */
    public boolean tryAcquire(AlertType type, String subject) {
        AlertType problem = problemOf(type);
        if (problem != null) {
            lastSent.remove(new Key(problem, subject));
            return true;
        }
        Instant now = clock.instant();
        boolean[] allowed = {false};
        lastSent.compute(new Key(type, subject), (key, last) -> {
            if (last == null || !now.isBefore(last.plus(repeatInterval))) {
                allowed[0] = true;
                return now;
            }
            return last;
        });
        return allowed[0];
    }

    /** Problem alert matching a recovery alert, or null if {@code type} is not a recovery alert. */
    static AlertType problemOf(AlertType type) {
        return switch (type) {
            case CAMERA_RECOVERED -> AlertType.CAMERA_OFFLINE;
            case STORAGE_RECOVERED -> AlertType.STORAGE_UNREACHABLE;
            default -> null;
        };
    }

    private record Key(AlertType type, String subject) {
    }
}

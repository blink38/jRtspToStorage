package org.jrtsptostorage.upload;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jrtsptostorage.config.BackoffProperties;
import org.jrtsptostorage.event.StorageReachabilityChangedEvent;
import org.junit.jupiter.api.Test;

/** RetryBackoff delays and StorageReachabilityTracker transitions. */
class RetryBackoffTest {

    private static final BackoffProperties BACKOFF =
            new BackoffProperties(Duration.ofSeconds(10), Duration.ofMinutes(10), 2.0);

    @Test
    void delayGrowsExponentiallyUpToMax() {
        assertThat(RetryBackoff.delay(BACKOFF, 1)).isEqualTo(Duration.ofSeconds(10));
        assertThat(RetryBackoff.delay(BACKOFF, 2)).isEqualTo(Duration.ofSeconds(20));
        assertThat(RetryBackoff.delay(BACKOFF, 3)).isEqualTo(Duration.ofSeconds(40));
        assertThat(RetryBackoff.delay(BACKOFF, 6)).isEqualTo(Duration.ofSeconds(320));
        assertThat(RetryBackoff.delay(BACKOFF, 7)).isEqualTo(Duration.ofMinutes(10));
        assertThat(RetryBackoff.delay(BACKOFF, 10_000)).isEqualTo(Duration.ofMinutes(10));
    }

    @Test
    void attemptZeroOrNegativeUsesInitial() {
        assertThat(RetryBackoff.delay(BACKOFF, 0)).isEqualTo(Duration.ofSeconds(10));
        assertThat(RetryBackoff.delay(BACKOFF, -3)).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void initialAboveMaxIsCapped() {
        BackoffProperties b = new BackoffProperties(Duration.ofHours(1), Duration.ofMinutes(1), 2.0);
        assertThat(RetryBackoff.delay(b, 1)).isEqualTo(Duration.ofMinutes(1));
    }

    @Test
    void reachabilityEventsOnTransitionsOnly() {
        List<Object> events = new ArrayList<>();
        java.time.Clock clock = java.time.Clock.fixed(Instant.parse("2026-11-29T17:45:00Z"), java.time.ZoneOffset.UTC);
        StorageReachabilityTracker tracker = new StorageReachabilityTracker(events::add, clock);
        assertThat(tracker.isReachable("nas")).isTrue();
        tracker.success("nas"); // initial state is reachable: no event
        assertThat(events).isEmpty();
        tracker.failure("nas", "auth failed for rtsp://u:pw@h");
        tracker.failure("nas", "again");
        assertThat(tracker.isReachable("nas")).isFalse();
        assertThat(tracker.isReachable("minio")).isTrue();
        tracker.success("nas");
        tracker.success("nas");
        assertThat(events).containsExactly(
                new StorageReachabilityChangedEvent("nas", false, "auth failed for rtsp://u:***@h", clock.instant()),
                new StorageReachabilityChangedEvent("nas", true, null, clock.instant()));
    }
}

package org.jrtsptostorage.recording;

import java.time.Duration;
import org.jrtsptostorage.config.BackoffProperties;

/** Exponential backoff: initial, initial*m, initial*m², ... capped at max. Not thread-safe. */
public class Backoff {

    private final BackoffProperties properties;
    private Duration next;

    public Backoff(BackoffProperties properties) {
        this.properties = properties;
        reset();
    }

    /** Returns the delay to wait now and advances to the following one. */
    public Duration nextDelay() {
        Duration current = next;
        double scaled = current.toNanos() * properties.multiplier();
        long max = properties.max().toNanos();
        next = scaled >= max ? properties.max() : Duration.ofNanos((long) scaled);
        return current;
    }

    /** Back to the initial delay (after a stable run). */
    public void reset() {
        next = min(properties.initial(), properties.max());
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }
}

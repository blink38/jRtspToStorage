package org.jrtsptostorage.upload;

import java.time.Duration;

import org.jrtsptostorage.config.BackoffProperties;

/** Exponential backoff delay computation: {@code min(initial * multiplier^(attempt-1), max)}. */
final class RetryBackoff {

    private RetryBackoff() {
    }

    /**
     * @param attempt number of failed attempts so far (1 for the first retry)
     */
    static Duration delay(BackoffProperties backoff, int attempt) {
        double factor = Math.pow(backoff.multiplier(), Math.max(0, attempt - 1));
        double millis = backoff.initial().toMillis() * factor;
        long max = backoff.max().toMillis();
        if (Double.isNaN(millis) || millis >= max) {
            return backoff.max();
        }
        return Duration.ofMillis((long) millis);
    }
}

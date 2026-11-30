package org.jrtsptostorage.recording;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.jrtsptostorage.config.BackoffProperties;
import org.junit.jupiter.api.Test;

class BackoffTest {

    @Test
    void growsExponentiallyUpToMax() {
        Backoff backoff = new Backoff(new BackoffProperties(Duration.ofSeconds(2), Duration.ofSeconds(20), 2.0));
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofSeconds(2));
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofSeconds(4));
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofSeconds(8));
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofSeconds(16));
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofSeconds(20));
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofSeconds(20));
    }

    @Test
    void resetGoesBackToInitial() {
        Backoff backoff = new Backoff(new BackoffProperties(Duration.ofSeconds(2), Duration.ofMinutes(5), 2.0));
        backoff.nextDelay();
        backoff.nextDelay();
        backoff.reset();
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void fractionalMultiplier() {
        Backoff backoff = new Backoff(new BackoffProperties(Duration.ofSeconds(10), Duration.ofMinutes(1), 1.5));
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofSeconds(10));
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofSeconds(15));
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofMillis(22_500));
    }

    @Test
    void multiplierOneIsConstant() {
        Backoff backoff = new Backoff(new BackoffProperties(Duration.ofSeconds(3), Duration.ofMinutes(1), 1.0));
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofSeconds(3));
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void initialAboveMaxIsCapped() {
        Backoff backoff = new Backoff(new BackoffProperties(Duration.ofMinutes(10), Duration.ofMinutes(5), 2.0));
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofMinutes(5));
        assertThat(backoff.nextDelay()).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void neverOverflowsAfterManyAttempts() {
        Backoff backoff = new Backoff(new BackoffProperties(Duration.ofSeconds(2), Duration.ofMinutes(5), 10.0));
        for (int i = 0; i < 1_000; i++) {
            assertThat(backoff.nextDelay()).isBetween(Duration.ofSeconds(2), Duration.ofMinutes(5));
        }
    }

    @Test
    void recorderListenerThreeArgumentCallbackDefaultsToTwoArguments() {
        long[] seen = new long[2];
        RecorderListener listener = (bytes, frames) -> {
            seen[0] = bytes;
            seen[1] = frames;
        };
        listener.onProgress(10, 20, 30);
        assertThat(seen).containsExactly(10, 20);
    }
}

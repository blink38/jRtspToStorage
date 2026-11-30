package org.jrtsptostorage.alerting;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.jrtsptostorage.testsupport.MutableClock;
import org.jrtsptostorage.testsupport.TestProps;
import org.junit.jupiter.api.Test;

class AlertThrottlerTest {

    private final MutableClock clock = MutableClock.at("2026-11-29T18:45:00");
    private final AlertThrottler throttler = new AlertThrottler(TestProps.alerting(), clock); // repeat 6h

    @Test
    void sameAlertIsNotRepeatedBeforeTheRepeatInterval() {
        assertThat(throttler.tryAcquire(AlertType.CAMERA_OFFLINE, "salon")).isTrue();
        assertThat(throttler.tryAcquire(AlertType.CAMERA_OFFLINE, "salon")).isFalse();
        clock.advance(Duration.ofHours(6).minusSeconds(1));
        assertThat(throttler.tryAcquire(AlertType.CAMERA_OFFLINE, "salon")).isFalse();
        clock.advance(Duration.ofSeconds(1));
        assertThat(throttler.tryAcquire(AlertType.CAMERA_OFFLINE, "salon")).isTrue();
        assertThat(throttler.tryAcquire(AlertType.CAMERA_OFFLINE, "salon")).isFalse();
    }

    @Test
    void keyIsTypeAndSubject() {
        assertThat(throttler.tryAcquire(AlertType.CAMERA_OFFLINE, "salon")).isTrue();
        assertThat(throttler.tryAcquire(AlertType.CAMERA_OFFLINE, "entree")).isTrue();
        assertThat(throttler.tryAcquire(AlertType.STORAGE_UNREACHABLE, "salon")).isTrue();
        assertThat(throttler.tryAcquire(AlertType.DAEMON_STARTED, null)).isTrue();
        assertThat(throttler.tryAcquire(AlertType.DAEMON_STARTED, null)).isFalse();
    }

    @Test
    void recoveryAlertsAreNeverThrottledAndResetTheProblemAlert() {
        assertThat(throttler.tryAcquire(AlertType.CAMERA_OFFLINE, "salon")).isTrue();
        assertThat(throttler.tryAcquire(AlertType.CAMERA_RECOVERED, "salon")).isTrue();
        assertThat(throttler.tryAcquire(AlertType.CAMERA_RECOVERED, "salon")).isTrue();
        assertThat(throttler.tryAcquire(AlertType.CAMERA_OFFLINE, "salon")).as("next outage reported at once").isTrue();

        assertThat(throttler.tryAcquire(AlertType.STORAGE_UNREACHABLE, "nas")).isTrue();
        assertThat(throttler.tryAcquire(AlertType.STORAGE_RECOVERED, "nas")).isTrue();
        assertThat(throttler.tryAcquire(AlertType.STORAGE_UNREACHABLE, "nas")).isTrue();
        assertThat(throttler.tryAcquire(AlertType.CAMERA_OFFLINE, "salon")).isFalse();
    }

    @Test
    void problemOfRecoveryTypes() {
        assertThat(AlertThrottler.problemOf(AlertType.CAMERA_RECOVERED)).isEqualTo(AlertType.CAMERA_OFFLINE);
        assertThat(AlertThrottler.problemOf(AlertType.STORAGE_RECOVERED)).isEqualTo(AlertType.STORAGE_UNREACHABLE);
        assertThat(AlertThrottler.problemOf(AlertType.SPOOL_NEARLY_FULL)).isNull();
    }

    @Test
    void textsFormatting() {
        assertThat(AlertTexts.duration(Duration.ofSeconds(-5))).isEqualTo("0 s");
        assertThat(AlertTexts.duration(Duration.ofSeconds(45))).isEqualTo("45 s");
        assertThat(AlertTexts.duration(Duration.ofMinutes(5))).isEqualTo("5 min");
        assertThat(AlertTexts.duration(Duration.ofMinutes(59).plusSeconds(59))).isEqualTo("59 min");
        assertThat(AlertTexts.duration(Duration.ofHours(1))).isEqualTo("1 h");
        assertThat(AlertTexts.duration(Duration.ofMinutes(90))).isEqualTo("1 h 30 min");
        assertThat(AlertTexts.duration(Duration.ofDays(2))).isEqualTo("2 j");
        assertThat(AlertTexts.duration(Duration.ofHours(51))).isEqualTo("2 j 3 h");
        assertThat(AlertTexts.size(512)).isEqualTo("512 o");
        assertThat(AlertTexts.size(2048)).isEqualTo("2,0 Ko");
        assertThat(AlertTexts.size(3_565_158)).isEqualTo("3,4 Mo");
        assertThat(AlertTexts.size(8L * 1024 * 1024 * 1024)).isEqualTo("8,0 Go");
        assertThat(AlertTexts.size(5L * 1024 * 1024 * 1024 * 1024 * 1024)).isEqualTo("5120,0 To");
        assertThat(AlertTexts.plural(1, "segment", "segments")).isEqualTo("1 segment");
        assertThat(AlertTexts.plural(0, "segment", "segments")).isEqualTo("0 segment");
        assertThat(AlertTexts.plural(3, "segment", "segments")).isEqualTo("3 segments");
    }
}

package org.jrtsptostorage.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("recording")
public record RecordingProperties(
        @NotNull @DefaultValue("/usr/bin/ffmpeg") Path ffmpegPath,
        @NotNull @DefaultValue("1m") Duration segmentDuration,
        @NotBlank @DefaultValue("tcp") String rtspTransport,
        @NotNull @DefaultValue("10s") Duration socketTimeout,
        @NotNull @DefaultValue("30s") Duration stallTimeout,
        /** ffmpeg {@code -use_wallclock_as_timestamps 1}: keeps audio/video in sync when the camera sends no RTCP. */
        @DefaultValue("true") boolean wallclockTimestamps,
        @Valid @NotNull @DefaultValue BackoffDefaults restartBackoff) {

    /** Restart backoff with defaults 2s / 5m / x2. */
    public record BackoffDefaults(
            @DefaultValue("2s") Duration initial,
            @DefaultValue("5m") Duration max,
            @DefaultValue("2.0") double multiplier) {

        public BackoffProperties toBackoff() {
            return new BackoffProperties(initial, max, multiplier);
        }
    }
}

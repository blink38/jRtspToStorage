package org.jrtsptostorage.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("upload")
public record UploadProperties(
        @Min(1) @DefaultValue("2") int parallelism,
        @Valid @NotNull @DefaultValue RetryBackoff retryBackoff,
        @Valid @NotNull @DefaultValue Live live) {

    /** Upload retry backoff with defaults 10s / 10m / x2. */
    public record RetryBackoff(
            @DefaultValue("10s") Duration initial,
            @DefaultValue("10m") Duration max,
            @DefaultValue("2.0") double multiplier) {

        public BackoffProperties toBackoff() {
            return new BackoffProperties(initial, max, multiplier);
        }
    }

    /** Live (in-progress segment) streaming to SSH storages. */
    public record Live(@NotNull @DefaultValue("2s") Duration flushInterval) {
    }
}

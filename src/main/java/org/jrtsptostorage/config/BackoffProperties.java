package org.jrtsptostorage.config;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;

/** Exponential backoff settings shared by ffmpeg restarts and upload retries. */
public record BackoffProperties(
        @NotNull Duration initial,
        @NotNull Duration max,
        @DecimalMin("1.0") double multiplier) {
}

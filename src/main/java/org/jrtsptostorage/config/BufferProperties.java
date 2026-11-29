package org.jrtsptostorage.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

/** In-RAM (tmpfs) buffer where ffmpeg writes segments in normal operation. */
@Validated
@ConfigurationProperties("buffer")
public record BufferProperties(
        @NotNull @DefaultValue("/var/lib/jrtsp/buffer") Path directory,
        @NotNull @DefaultValue("200MB") DataSize maxSize,
        @Min(1) @Max(100) @DefaultValue("70") int fallbackThreshold,
        @Min(1) @Max(100) @DefaultValue("90") int emergencyThreshold,
        @Min(1) @Max(100) @DefaultValue("50") int recoveryThreshold,
        @NotNull @DefaultValue("2m") Duration maxWait) {
}

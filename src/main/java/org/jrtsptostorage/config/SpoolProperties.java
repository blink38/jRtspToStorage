package org.jrtsptostorage.config;

import jakarta.validation.constraints.NotNull;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

/** On-disk fallback spool (USB drive recommended). */
@Validated
@ConfigurationProperties("spool")
public record SpoolProperties(
        @NotNull @DefaultValue("/var/lib/jrtsp/spool") Path directory,
        @NotNull @DefaultValue("8GB") DataSize maxSize,
        @NotNull @DefaultValue("5s") Duration scanInterval) {
}

package org.jrtsptostorage.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("recovery")
public record RecoveryProperties(@Valid @NotNull @DefaultValue LiveSegments liveSegments) {

    /** Repair of orphan remote {@code .live} files (e.g. after a power cut). */
    public record LiveSegments(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("true") boolean onStartup,
            @NotBlank @DefaultValue("0 */15 * * * *") String cron,
            @NotNull @DefaultValue("3m") Duration minAge) {
    }
}

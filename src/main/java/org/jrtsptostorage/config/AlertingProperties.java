package org.jrtsptostorage.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("alerting")
public record AlertingProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("jrtsp@localhost") String from,
        @NotNull @DefaultValue List<String> to,
        @NotNull @DefaultValue("5m") Duration cameraOfflineAfter,
        @NotNull @DefaultValue("15m") Duration storageUnreachableAfter,
        @Min(1) @Max(100) @DefaultValue("80") int spoolUsageWarning,
        @NotNull @DefaultValue("6h") Duration repeatInterval,
        @DefaultValue("true") boolean sendRecovery,
        @DefaultValue("true") boolean sendStartup) {
}

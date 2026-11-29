package org.jrtsptostorage.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("retention")
public record RetentionProperties(
        @NotBlank @DefaultValue("0 30 3 * * *") String cron,
        @Min(1) @DefaultValue("30") int defaultRetentionDays) {
}

package org.jrtsptostorage.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Named storages, bound from the root key {@code storages}. */
@Validated
@ConfigurationProperties
public record StorageProperties(@NotNull @DefaultValue Map<String, @Valid StorageConfig> storages) {

    /**
     * Union of SSH and MinIO settings; type-specific required fields are checked by
     * {@link ConfigurationValidator}.
     */
    public record StorageConfig(
            @NotNull StorageType type,
            Integer retentionDays,
            // SSH
            String host,
            @DefaultValue("22") int port,
            String user,
            Path privateKey,
            String privateKeyPassphrase,
            Path knownHosts,
            String basePath,
            Boolean liveStreaming,
            // MinIO
            String endpoint,
            String bucket,
            String accessKey,
            String secretKey,
            @DefaultValue("false") boolean createBucket) {

        /** Live streaming defaults to true for SSH storages; never enabled for MinIO. */
        public boolean liveStreamingEnabled() {
            return type == StorageType.SSH && (liveStreaming == null || liveStreaming);
        }

        public int effectiveRetentionDays(int defaultRetentionDays) {
            return retentionDays != null ? retentionDays : defaultRetentionDays;
        }

        @Override
        public String toString() {
            return "StorageConfig[type=" + type + ", host=" + host + ", port=" + port + ", user=" + user
                    + ", basePath=" + basePath + ", endpoint=" + endpoint + ", bucket=" + bucket
                    + ", retentionDays=" + retentionDays + ", liveStreaming=" + liveStreaming + "]";
        }
    }
}

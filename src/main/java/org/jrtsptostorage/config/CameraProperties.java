package org.jrtsptostorage.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Cameras, in the owner's format: {@code camera.flux.<name>.flux.{url,user,password}} and
 * {@code camera.flux.<name>.storages}.
 */
@Validated
@ConfigurationProperties("camera")
public record CameraProperties(@NotNull @DefaultValue Map<String, @Valid CameraConfig> flux) {

    public record CameraConfig(
            @Valid @NotNull Flux flux,
            @NotNull @DefaultValue List<String> storages) {
    }

    public record Flux(@NotBlank String url, String user, String password) {

        /** Never expose the password through logs. */
        @Override
        public String toString() {
            return "Flux[url=" + url + ", user=" + user + ", password=***]";
        }
    }
}

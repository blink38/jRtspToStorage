package org.jrtsptostorage.storage;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.log4j.Log4j2;
import org.jrtsptostorage.config.CameraProperties;
import org.jrtsptostorage.config.StorageProperties;
import org.jrtsptostorage.config.StorageType;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

/** Instantiates every configured storage through the factory matching its type. */
@Log4j2
@Component
public class StorageRegistry implements DisposableBean {

    private final Map<String, VideoStorage> storages = new LinkedHashMap<>();
    private final Map<String, List<VideoStorage>> byCamera = new LinkedHashMap<>();

    public StorageRegistry(StorageProperties storageProperties, CameraProperties cameraProperties,
            List<VideoStorageFactory> factories) {
        Map<StorageType, VideoStorageFactory> byType = factories.stream()
                .collect(Collectors.toMap(VideoStorageFactory::type, Function.identity()));
        storageProperties.storages().forEach((name, config) -> {
            VideoStorageFactory factory = byType.get(config.type());
            if (factory == null) {
                throw new IllegalStateException("No storage implementation for type " + config.type());
            }
            storages.put(name, factory.create(name, config));
            log.info("Storage {} ({}) registered", name, config.type());
        });
        cameraProperties.flux().forEach((camera, config) -> byCamera.put(camera,
                config.storages().stream().map(this::get).toList()));
    }

    public VideoStorage get(String name) {
        VideoStorage storage = storages.get(name);
        if (storage == null) {
            throw new IllegalArgumentException("Unknown storage " + name);
        }
        return storage;
    }

    public Collection<VideoStorage> all() {
        return storages.values();
    }

    /** Storages a camera's segments must be sent to (empty for an unknown camera). */
    public List<VideoStorage> forCamera(String camera) {
        return byCamera.getOrDefault(camera, List.of());
    }

    public List<LiveCapableStorage> liveStoragesForCamera(String camera) {
        return forCamera(camera).stream()
                .filter(LiveCapableStorage.class::isInstance)
                .map(LiveCapableStorage.class::cast)
                .filter(LiveCapableStorage::liveStreamingEnabled)
                .toList();
    }

    @Override
    public void destroy() {
        storages.values().forEach(s -> {
            try {
                s.close();
            } catch (RuntimeException e) {
                log.warn("Error closing storage {}: {}", s.name(), e.getMessage());
            }
        });
    }
}

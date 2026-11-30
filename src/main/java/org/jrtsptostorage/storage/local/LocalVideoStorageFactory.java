package org.jrtsptostorage.storage.local;

import org.jrtsptostorage.config.StorageProperties.StorageConfig;
import org.jrtsptostorage.config.StorageType;
import org.jrtsptostorage.storage.VideoStorage;
import org.jrtsptostorage.storage.VideoStorageFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

/** Creates {@link LocalVideoStorage}s (after configuration validation, which checks {@code base-path}). */
@Component
@DependsOn("configurationValidator")
public class LocalVideoStorageFactory implements VideoStorageFactory {

    @Override
    public StorageType type() {
        return StorageType.LOCAL;
    }

    @Override
    public VideoStorage create(String name, StorageConfig config) {
        return new LocalVideoStorage(name, config);
    }
}

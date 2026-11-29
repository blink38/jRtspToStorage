package org.jrtsptostorage.storage.minio;

import org.jrtsptostorage.config.StorageProperties.StorageConfig;
import org.jrtsptostorage.config.StorageType;
import org.jrtsptostorage.storage.VideoStorage;
import org.jrtsptostorage.storage.VideoStorageFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

/** Creates {@link MinioVideoStorage}s (after configuration validation, which checks the required fields). */
@Component
@DependsOn("configurationValidator")
public class MinioVideoStorageFactory implements VideoStorageFactory {

    @Override
    public StorageType type() {
        return StorageType.MINIO;
    }

    @Override
    public VideoStorage create(String name, StorageConfig config) {
        return new MinioVideoStorage(name, config);
    }
}

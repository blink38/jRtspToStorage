package org.jrtsptostorage.storage;

import org.jrtsptostorage.config.StorageProperties.StorageConfig;
import org.jrtsptostorage.config.StorageType;

/** Creates storages of one type; one Spring bean per type. */
public interface VideoStorageFactory {

    StorageType type();

    VideoStorage create(String name, StorageConfig config);
}

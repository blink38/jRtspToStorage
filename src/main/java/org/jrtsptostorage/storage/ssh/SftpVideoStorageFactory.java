package org.jrtsptostorage.storage.ssh;

import org.jrtsptostorage.config.StorageProperties.StorageConfig;
import org.jrtsptostorage.config.StorageType;
import org.jrtsptostorage.storage.VideoStorage;
import org.jrtsptostorage.storage.VideoStorageFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

/**
 * Creates {@link SftpVideoStorage}s. Depends on the configuration validator so that a missing key or
 * {@code known_hosts} file is reported by the validator before the private key is loaded.
 */
@Component
@DependsOn("configurationValidator")
public class SftpVideoStorageFactory implements VideoStorageFactory {

    @Override
    public StorageType type() {
        return StorageType.SSH;
    }

    @Override
    public VideoStorage create(String name, StorageConfig config) {
        return new SftpVideoStorage(name, config);
    }
}

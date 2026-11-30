package org.jrtsptostorage.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jrtsptostorage.config.StorageProperties;
import org.jrtsptostorage.config.StorageProperties.StorageConfig;
import org.jrtsptostorage.config.StorageType;
import org.jrtsptostorage.testsupport.TestProps;
import org.junit.jupiter.api.Test;

class StorageRegistryTest {

    private final LiveCapableStorage nas = mock(LiveCapableStorage.class);
    private final LiveCapableStorage nasNoLive = mock(LiveCapableStorage.class);
    private final VideoStorage minio = mock(VideoStorage.class);

    private static VideoStorageFactory factory(StorageType type, Map<String, VideoStorage> byName) {
        return new VideoStorageFactory() {
            @Override
            public StorageType type() {
                return type;
            }

            @Override
            public VideoStorage create(String name, StorageConfig config) {
                return byName.get(name);
            }
        };
    }

    private StorageRegistry registry() {
        when(nas.name()).thenReturn("nas");
        when(nas.liveStreamingEnabled()).thenReturn(true);
        when(nasNoLive.name()).thenReturn("nas2");
        when(nasNoLive.liveStreamingEnabled()).thenReturn(false);
        when(minio.name()).thenReturn("minio");
        Map<String, StorageConfig> configs = new LinkedHashMap<>();
        configs.put("nas", TestProps.ssh(Path.of("k"), Path.of("h")));
        configs.put("nas2", TestProps.ssh(Path.of("k"), Path.of("h")));
        configs.put("minio", TestProps.minio());
        return new StorageRegistry(new StorageProperties(configs),
                TestProps.cameras(Map.of("salon", List.of("nas", "minio", "nas2"), "entree", List.of("minio"))),
                List.of(factory(StorageType.SSH, Map.of("nas", nas, "nas2", nasNoLive)),
                        factory(StorageType.MINIO, Map.of("minio", minio))));
    }

    @Test
    void createsStoragesAndMapsCameras() {
        StorageRegistry registry = registry();
        assertThat(registry.all()).containsExactly(nas, nasNoLive, minio);
        assertThat(registry.get("minio")).isSameAs(minio);
        assertThat(registry.forCamera("salon")).containsExactly(nas, minio, nasNoLive);
        assertThat(registry.forCamera("entree")).containsExactly(minio);
        assertThat(registry.forCamera("unknown")).isEmpty();
        assertThat(registry.liveStoragesForCamera("salon")).containsExactly(nas);
        assertThat(registry.liveStoragesForCamera("entree")).isEmpty();
        assertThatThrownBy(() -> registry.get("nope")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void missingFactoryFailsFast() {
        assertThatThrownBy(() -> new StorageRegistry(
                new StorageProperties(Map.of("minio", TestProps.minio())), TestProps.camera("salon", "minio"),
                List.of(factory(StorageType.SSH, Map.of()))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MINIO");
    }

    @Test
    void destroyClosesEveryStorageEvenIfOneFails() {
        StorageRegistry registry = registry();
        doThrow(new IllegalStateException("already closed")).when(nas).close();
        registry.destroy();
        verify(nas).close();
        verify(nasNoLive).close();
        verify(minio).close();
    }

    @Test
    void storageExceptionKeepsCause() {
        Exception cause = new java.io.IOException("io");
        assertThat(new StorageException("m", cause)).hasMessage("m").hasCause(cause);
        assertThat(new StorageException("m")).hasNoCause();
    }
}

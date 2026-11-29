package org.jrtsptostorage.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ConfigurationBindingTest {

    @EnableConfigurationProperties({CameraProperties.class, StorageProperties.class, RecordingProperties.class})
    static class Config {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Config.class);

    @Test
    void bindsOwnerCameraFormatAndRootStorages() {
        runner.withPropertyValues(
                        "camera.flux.salon_1.flux.url=rtsp://192.168.0.94:554/h264/ch1/main/av_stream",
                        "camera.flux.salon_1.flux.user=admin",
                        "camera.flux.salon_1.flux.password=secret",
                        "camera.flux.salon_1.storages[0]=nas-cache",
                        "storages.nas-cache.type=ssh",
                        "storages.nas-cache.host=192.168.0.10",
                        "storages.nas-cache.base-path=/data/videos",
                        "storages.minio-local.type=minio",
                        "storages.minio-local.retention-days=15",
                        "recording.segment-duration=10s")
                .run(ctx -> {
                    CameraProperties cams = ctx.getBean(CameraProperties.class);
                    assertThat(cams.flux()).containsOnlyKeys("salon_1");
                    assertThat(cams.flux().get("salon_1").flux().user()).isEqualTo("admin");
                    assertThat(cams.flux().get("salon_1").storages()).containsExactly("nas-cache");
                    assertThat(cams.flux().get("salon_1").flux().toString()).doesNotContain("secret");

                    StorageProperties st = ctx.getBean(StorageProperties.class);
                    assertThat(st.storages()).containsOnlyKeys("nas-cache", "minio-local");
                    assertThat(st.storages().get("nas-cache").port()).isEqualTo(22);
                    assertThat(st.storages().get("nas-cache").liveStreamingEnabled()).isTrue();
                    assertThat(st.storages().get("minio-local").liveStreamingEnabled()).isFalse();
                    assertThat(st.storages().get("minio-local").effectiveRetentionDays(30)).isEqualTo(15);

                    RecordingProperties rec = ctx.getBean(RecordingProperties.class);
                    assertThat(rec.segmentDuration()).isEqualTo(Duration.ofSeconds(10));
                    assertThat(rec.restartBackoff().initial()).isEqualTo(Duration.ofSeconds(2));
                });
    }
}

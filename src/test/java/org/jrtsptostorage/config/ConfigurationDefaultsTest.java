package org.jrtsptostorage.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.context.annotation.Bean;

/** Binding of every properties record: spec defaults, enum type parsing and Bean Validation. */
class ConfigurationDefaultsTest {

    @EnableConfigurationProperties({CameraProperties.class, StorageProperties.class, RecordingProperties.class,
            BufferProperties.class, SpoolProperties.class, UploadProperties.class, RecoveryProperties.class,
            RetentionProperties.class, AlertingProperties.class})
    static class Config {

        @Bean
        static LocalValidatorFactoryBean configurationPropertiesValidator() {
            return new LocalValidatorFactoryBean();
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Config.class);

    @Test
    void defaultsMatchSpecification() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            RecordingProperties rec = ctx.getBean(RecordingProperties.class);
            assertThat(rec.ffmpegPath()).isEqualTo(Path.of("/usr/bin/ffmpeg"));
            assertThat(rec.segmentDuration()).isEqualTo(Duration.ofMinutes(1));
            assertThat(rec.rtspTransport()).isEqualTo("tcp");
            assertThat(rec.socketTimeout()).isEqualTo(Duration.ofSeconds(10));
            assertThat(rec.stallTimeout()).isEqualTo(Duration.ofSeconds(30));
            assertThat(rec.wallclockTimestamps()).isTrue();
            BackoffProperties restart = rec.restartBackoff().toBackoff();
            assertThat(restart).isEqualTo(new BackoffProperties(Duration.ofSeconds(2), Duration.ofMinutes(5), 2.0));

            BufferProperties buf = ctx.getBean(BufferProperties.class);
            assertThat(buf.directory()).isEqualTo(Path.of("/var/lib/jrtsp/buffer"));
            assertThat(buf.maxSize()).isEqualTo(DataSize.ofMegabytes(200));
            assertThat(buf.fallbackThreshold()).isEqualTo(70);
            assertThat(buf.emergencyThreshold()).isEqualTo(90);
            assertThat(buf.recoveryThreshold()).isEqualTo(50);
            assertThat(buf.maxWait()).isEqualTo(Duration.ofMinutes(2));

            SpoolProperties spool = ctx.getBean(SpoolProperties.class);
            assertThat(spool.directory()).isEqualTo(Path.of("/var/lib/jrtsp/spool"));
            assertThat(spool.maxSize()).isEqualTo(DataSize.ofGigabytes(8));
            assertThat(spool.scanInterval()).isEqualTo(Duration.ofSeconds(5));

            UploadProperties up = ctx.getBean(UploadProperties.class);
            assertThat(up.parallelism()).isEqualTo(2);
            assertThat(up.retryBackoff().toBackoff())
                    .isEqualTo(new BackoffProperties(Duration.ofSeconds(10), Duration.ofMinutes(10), 2.0));
            assertThat(up.live().flushInterval()).isEqualTo(Duration.ofSeconds(2));

            RecoveryProperties.LiveSegments live = ctx.getBean(RecoveryProperties.class).liveSegments();
            assertThat(live.enabled()).isTrue();
            assertThat(live.onStartup()).isTrue();
            assertThat(live.cron()).isEqualTo("0 */15 * * * *");
            assertThat(live.minAge()).isEqualTo(Duration.ofMinutes(3));

            RetentionProperties ret = ctx.getBean(RetentionProperties.class);
            assertThat(ret.cron()).isEqualTo("0 30 3 * * *");
            assertThat(ret.defaultRetentionDays()).isEqualTo(30);

            AlertingProperties al = ctx.getBean(AlertingProperties.class);
            assertThat(al.enabled()).isTrue();
            assertThat(al.to()).isEmpty();
            assertThat(al.cameraOfflineAfter()).isEqualTo(Duration.ofMinutes(5));
            assertThat(al.storageUnreachableAfter()).isEqualTo(Duration.ofMinutes(15));
            assertThat(al.spoolUsageWarning()).isEqualTo(80);
            assertThat(al.repeatInterval()).isEqualTo(Duration.ofHours(6));
            assertThat(al.sendRecovery()).isTrue();
            assertThat(al.sendStartup()).isTrue();

            assertThat(ctx.getBean(CameraProperties.class).flux()).isEmpty();
            assertThat(ctx.getBean(StorageProperties.class).storages()).isEmpty();
        });
    }

    @Test
    void storageTypeIsCaseInsensitive() {
        runner.withPropertyValues("storages.a.type=ssh", "storages.b.type=MINIO", "storages.b.create-bucket=true")
                .run(ctx -> {
                    StorageProperties st = ctx.getBean(StorageProperties.class);
                    assertThat(st.storages().get("a").type()).isEqualTo(StorageType.SSH);
                    assertThat(st.storages().get("b").type()).isEqualTo(StorageType.MINIO);
                    assertThat(st.storages().get("b").createBucket()).isTrue();
                    assertThat(st.storages().get("a").effectiveRetentionDays(30)).isEqualTo(30);
                });
    }

    @Test
    void unknownStorageTypeFailsBinding() {
        runner.withPropertyValues("storages.a.type=ftp").run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void missingStorageTypeFailsValidation() {
        runner.withPropertyValues("storages.a.host=h").run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void missingCameraUrlFailsValidation() {
        runner.withPropertyValues("camera.flux.salon.flux.user=admin", "camera.flux.salon.storages[0]=a")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void outOfRangeThresholdFailsValidation() {
        runner.withPropertyValues("buffer.emergency-threshold=101").run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void storageConfigToStringHidesSecrets() {
        runner.withPropertyValues("storages.m.type=minio", "storages.m.secret-key=topsecret",
                "storages.m.access-key=myaccess", "storages.s.type=ssh",
                "storages.s.private-key-passphrase=mypassphrase")
                .run(ctx -> {
                    StorageProperties st = ctx.getBean(StorageProperties.class);
                    assertThat(st.storages().get("m").toString()).doesNotContain("topsecret", "myaccess");
                    assertThat(st.storages().get("s").toString()).doesNotContain("mypassphrase");
                });
    }

    @Test
    void lifecyclePhasesOrder() {
        assertThat(LifecyclePhases.RECORDING).isGreaterThan(LifecyclePhases.SCANNER);
        assertThat(LifecyclePhases.SCANNER).isGreaterThan(LifecyclePhases.UPLOAD);
        assertThat(LifecyclePhases.UPLOAD).isGreaterThan(LifecyclePhases.BUFFER);
    }
}

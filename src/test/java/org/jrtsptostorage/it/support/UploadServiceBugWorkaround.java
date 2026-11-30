package org.jrtsptostorage.it.support;

import java.time.Clock;
import org.jrtsptostorage.config.UploadProperties;
import org.jrtsptostorage.spool.UploadStateStore;
import org.jrtsptostorage.storage.StorageRegistry;
import org.jrtsptostorage.upload.UploadService;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;

/**
 * TEST-ONLY WORKAROUND for a production bug (see {@code DaemonStartupIT}): {@link UploadService} declares two
 * constructors and none is annotated {@code @Autowired}, so Spring looks for a default constructor and the daemon
 * context fails to start ("No default constructor found"). This configuration re-declares the {@code uploadService}
 * bean through its public constructor (requires {@code spring.main.allow-bean-definition-overriding=true}) so that
 * the other scenarios can exercise the real daemon. Remove it once the production class is fixed.
 */
@TestConfiguration(proxyBeanMethods = false)
public class UploadServiceBugWorkaround {

    @Bean
    UploadService uploadService(UploadProperties properties, StorageRegistry registry, UploadStateStore store,
            ApplicationEventPublisher publisher, Clock clock) {
        return new UploadService(properties, registry, store, publisher, clock);
    }
}

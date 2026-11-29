package org.jrtsptostorage.util;

import java.time.Clock;
import java.time.ZoneId;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Single time source (Europe/Paris), injected everywhere time matters so it can be fixed in tests. */
@Configuration(proxyBeanMethods = false)
public class ClockConfiguration {

    public static final ZoneId ZONE = ZoneId.of("Europe/Paris");

    @Bean
    public Clock clock() {
        return Clock.system(ZONE);
    }
}

package com.example.configproto.api;

import com.example.configproto.store.InMemoryConfigStore;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Verdrahtet, was selbst kein Spring kennt. Schemas und Engine kommen aus dem {@link SchemaCatalog}. */
@Configuration
@EnableConfigurationProperties(ConfigProperties.class)
public class AppConfig {

    /** Bestimmt, welche geplanten Enddaten erreicht sind. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    InMemoryConfigStore configStore(ConfigProperties properties) {
        return new InMemoryConfigStore(properties.historyLimit());
    }
}

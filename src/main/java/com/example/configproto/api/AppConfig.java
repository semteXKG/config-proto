package com.example.configproto.api;

import com.example.configproto.store.InMemoryConfigStore;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Verdrahtet, was selbst kein Spring kennt. Schemas und Engine kommen aus dem {@link SchemaCatalog}. */
@Configuration
@EnableConfigurationProperties(ConfigProperties.class)
public class AppConfig {

    @Bean
    InMemoryConfigStore configStore(ConfigProperties properties) {
        return new InMemoryConfigStore(properties.historyLimit());
    }
}

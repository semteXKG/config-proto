package com.example.configproto.api;

import com.example.configproto.engine.SchemaRegistry;
import com.example.configproto.engine.VersionLifecycle;
import com.example.configproto.engine.VersionPolicy;
import com.example.configproto.engine.WritePipeline;
import com.example.configproto.schema.example.ExampleSchema;
import com.example.configproto.store.InMemoryConfigStore;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Verdrahtet die Spring-freie Engine. Die Registry prüft die Schema-Deklarationen beim Start. */
@Configuration
@EnableConfigurationProperties(ConfigProperties.class)
public class AppConfig {

    @Bean
    SchemaRegistry schemaRegistry() {
        return ExampleSchema.registry();
    }

    @Bean
    WritePipeline writePipeline(SchemaRegistry registry) {
        return new WritePipeline(registry);
    }

    @Bean
    VersionLifecycle versionLifecycle(SchemaRegistry registry, ConfigProperties properties) {
        Map<Integer, VersionPolicy> policies = new HashMap<>();
        properties.versions().forEach((version, s) ->
                policies.put(version, new VersionPolicy(s.status(), instant(s.deprecation()), instant(s.sunset()))));
        return new VersionLifecycle(registry, policies);
    }

    @Bean
    InMemoryConfigStore configStore(ConfigProperties properties) {
        return new InMemoryConfigStore(properties.historyLimit());
    }

    private static Instant instant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }
}

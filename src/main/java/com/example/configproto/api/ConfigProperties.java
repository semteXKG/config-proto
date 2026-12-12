package com.example.configproto.api;

import com.example.configproto.engine.ConflictPolicy;
import com.example.configproto.engine.VersionStatus;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Betriebskonfiguration unter {@code config.*}.
 *
 * <pre>
 * config.conflict-policy=REJECT
 * config.history-limit=50
 * config.schema-dir=schemas
 * config.versions.1.status=DEPRECATED
 * config.versions.1.deprecation=2026-06-01T00:00:00Z
 * config.versions.1.sunset=2027-06-30T00:00:00Z
 * </pre>
 */
@ConfigurationProperties("config")
public record ConfigProperties(
        @DefaultValue("REJECT") ConflictPolicy conflictPolicy,
        @DefaultValue("50") int historyLimit,
        @DefaultValue("schemas") String schemaDir,
        Map<Integer, VersionSettings> versions) {

    public ConfigProperties {
        versions = versions == null ? Map.of() : Map.copyOf(versions);
    }

    /** Zeitpunkte als ISO-8601-Instant, z.B. {@code 2027-06-30T00:00:00Z}. */
    public record VersionSettings(@DefaultValue("SUPPORTED") VersionStatus status, String deprecation,
                                  String sunset) {
    }
}

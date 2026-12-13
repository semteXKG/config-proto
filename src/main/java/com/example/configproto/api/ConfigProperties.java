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
 * config.schemas.sensor.versions.1.status=DEPRECATED
 * config.schemas.sensor.versions.1.deprecation=2026-06-01T00:00:00Z
 * config.schemas.sensor.versions.1.read-only-from=2027-04-30T00:00:00Z
 * config.schemas.sensor.versions.1.sunset=2027-06-30T00:00:00Z
 * </pre>
 */
@ConfigurationProperties("config")
public record ConfigProperties(
        @DefaultValue("REJECT") ConflictPolicy conflictPolicy,
        @DefaultValue("50") int historyLimit,
        @DefaultValue("schemas") String schemaDir,
        Map<String, SchemaSettings> schemas) {

    public ConfigProperties {
        schemas = schemas == null ? Map.of() : Map.copyOf(schemas);
    }

    /** Einstellungen zu einem Schema, abgelegt unter dessen ID. */
    public record SchemaSettings(Map<Integer, VersionSettings> versions) {

        public SchemaSettings {
            versions = versions == null ? Map.of() : Map.copyOf(versions);
        }
    }

    /**
     * Zeitpunkte als ISO-8601-Instant, z.B. {@code 2027-06-30T00:00:00Z}. Sie wirken von selbst, sobald sie erreicht sind,
     * und gehen denen aus {@code retire} im Schema vor.
     */
    public record VersionSettings(@DefaultValue("SUPPORTED") VersionStatus status, String deprecation,
                                  String readOnlyFrom, String sunset) {
    }
}

package com.example.configproto.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.configproto.engine.ConflictPolicy;
import com.example.configproto.engine.Json;
import com.example.configproto.engine.Migration;
import com.example.configproto.engine.SchemaDefinitionException;
import com.example.configproto.engine.VersionStatus;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Start mit mehreren Schemas: eigene Migrationen und Versionsstatus gehören immer zu einem Schema. */
class SchemaCatalogTest {

    @TempDir
    Path dir;

    private void schema(String id, int version, String rest) throws IOException {
        Files.createDirectories(dir.resolve(id));
        Files.writeString(dir.resolve(id).resolve("v" + version + ".json"),
                "{\"id\":\"" + id + "\",\"version\":" + version + "," + rest + "}");
    }

    private SchemaCatalog catalog(Map<String, ConfigProperties.SchemaSettings> settings, SchemaMigration... migrations) {
        return new SchemaCatalog(new ConfigProperties(ConflictPolicy.REJECT, 50, dir.toString(), settings),
                List.of(migrations), Clock.systemUTC());
    }

    private static Map<String, ConfigProperties.SchemaSettings> readOnly(String schema, int version) {
        return settings(schema, version, VersionStatus.READ_ONLY, "2026-01-01T00:00:00Z", null, null);
    }

    private static Map<String, ConfigProperties.SchemaSettings> settings(String schema, int version, VersionStatus status,
                                                                         String deprecation, String readOnlyFrom, String sunset) {
        return Map.of(schema, new ConfigProperties.SchemaSettings(Map.of(version,
                new ConfigProperties.VersionSettings(status, deprecation, readOnlyFrom, sunset))));
    }

    private static Migration portToText() {
        return Migration.of(1, doc -> {
            ObjectNode out = doc.deepCopy();
            if (out.has("port")) out.put("port", out.get("port").asText());
            return out;
        }, doc -> {
            ObjectNode out = doc.deepCopy();
            if (out.has("port")) out.put("port", Integer.parseInt(out.get("port").asText()));
            return out;
        });
    }

    @Test
    void javaMigrationsApplyToOneSchemaOnly() throws IOException {
        String v1 = "\"fields\":[{\"name\":\"port\",\"type\":\"int\"}]";
        schema("a", 1, v1);
        schema("a", 2, "\"fields\":[{\"name\":\"port\",\"type\":\"string\",\"down\":\"map\"}]");
        schema("b", 1, v1);
        schema("b", 2, "\"fields\":[{\"name\":\"x\",\"type\":\"int\"}]");

        SchemaCatalog catalog = catalog(Map.of(), new SchemaMigration("a", portToText()));

        assertThat(catalog.find("a").orElseThrow().registry().toLatest(Json.parse("{\"port\":1}"), 1))
                .isEqualTo(Json.parse("{\"port\":\"1\"}"));
        assertThat(catalog.find("b").orElseThrow().registry().toLatest(Json.parse("{\"port\":1}"), 1))
                .isEqualTo(Json.parse("{\"port\":1}"));
        assertThatThrownBy(() -> catalog(Map.of())).isInstanceOf(SchemaDefinitionException.class)
                .hasMessageContaining("a: v2.port");
    }

    @Test
    void statusAppliesToOneSchemaOnly() throws IOException {
        for (String id : List.of("a", "b")) {
            schema(id, 1, "\"fields\":[]");
            schema(id, 2, "\"fields\":[]");
        }

        SchemaCatalog catalog = catalog(readOnly("a", 1));

        assertThat(catalog.find("a").orElseThrow().lifecycle().policy(1).status()).isEqualTo(VersionStatus.READ_ONLY);
        assertThat(catalog.find("b").orElseThrow().lifecycle().policy(1).status()).isEqualTo(VersionStatus.SUPPORTED);
    }

    /** Ohne Datum gäbe es keinen gültigen Deprecation-Header, und Clients erführen nichts vom Ende. */
    @Test
    void anEndNeedsAnAnnouncement() throws IOException {
        schema("a", 1, "\"fields\":[]");
        schema("a", 2, "\"fields\":[]");
        String end = "2027-01-01T00:00:00Z";

        for (Map<String, ConfigProperties.SchemaSettings> silent : List.of(
                settings("a", 1, VersionStatus.DEPRECATED, null, null, null),
                settings("a", 1, VersionStatus.READ_ONLY, null, null, null),
                settings("a", 1, VersionStatus.SUPPORTED, null, null, end),
                settings("a", 1, VersionStatus.SUPPORTED, null, end, null))) {
            assertThatThrownBy(() -> catalog(silent)).isInstanceOf(SchemaDefinitionException.class)
                    .hasMessageContaining("config.schemas.a").hasMessageContaining("deprecation");
        }
        assertThatThrownBy(() -> catalog(settings("a", 1, VersionStatus.SUPPORTED, end, "2028-01-01T00:00:00Z", "2027-06-01T00:00:00Z")))
                .hasMessageContaining("Reihenfolge");
        assertThatThrownBy(() -> catalog(settings("a", 1, VersionStatus.SUPPORTED, "1.1.2027", null, null)))
                .isInstanceOf(SchemaDefinitionException.class).hasMessageContaining("1.1.2027");
        assertThat(catalog(settings("a", 1, VersionStatus.GONE, null, null, null)).all()).hasSize(1);

        // Wer nur das Ende aus einem Plan verschiebt, muss den Beginn nicht wiederholen.
        schema("a", 3, "\"fields\":[],\"retire\":{\"olderThan\":3,\"deprecatedFrom\":\"2026-01-01T00:00:00Z\"}");
        assertThat(catalog(settings("a", 1, VersionStatus.SUPPORTED, null, null, end)).all()).hasSize(1);
    }

    @Test
    void settingsAndMigrationsForUnknownSchemasAreErrors() throws IOException {
        schema("a", 1, "\"fields\":[]");

        assertThatThrownBy(() -> catalog(readOnly("tippfehler", 1))).isInstanceOf(SchemaDefinitionException.class)
                .hasMessageContaining("tippfehler");
        assertThatThrownBy(() -> catalog(Map.of(), new SchemaMigration("tippfehler", portToText())))
                .isInstanceOf(SchemaDefinitionException.class).hasMessageContaining("tippfehler");
    }

    @Test
    void errorsOfAllSchemasAreReportedAtOnce() throws IOException {
        schema("a", 1, "\"fields\":[{\"name\":\"x\"}]");
        schema("b", 1, "\"fields\":[{\"name\":\"y\"}]");

        assertThatThrownBy(() -> catalog(Map.of())).hasMessageContaining("a: v1.x").hasMessageContaining("b: v1.y");
    }

    @Test
    void anEmptyFolderIsAValidStart() {
        assertThat(catalog(Map.of()).all()).isEmpty();
    }
}

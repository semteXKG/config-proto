package com.example.configproto;

import com.example.configproto.engine.Json;
import com.example.configproto.engine.SchemaRegistry;
import com.example.configproto.schema.SchemaDirectory;
import com.example.configproto.schema.SchemaJson;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/** Gemeinsame Testdaten aus SPEC.md. */
public final class Fixtures {

    /** Gespeicherter Ausgangszustand (v3) aus SPEC.md. */
    public static final String STORED = """
            {"name":"Sensor Halle 3","url":"http://10.0.4.12:8080","profile":"PERF","timeoutMs":30000,
             "labels":[{"id":"l1","key":"zone","value":"A"},{"id":"l2","key":"owner","value":"ops"}]}""";

    private static final Path SCHEMAS = Path.of("src/test/resources/schemas");

    private Fixtures() {
    }

    /** Beispiel-Schema v1–v3 aus SPEC.md, aus den JSON-Dateien in {@code src/test/resources/schemas/sensor}. */
    public static SchemaRegistry registry() {
        return new SchemaRegistry(SchemaJson.toVersions(
                new SchemaDirectory(SCHEMAS).load().get("sensor")), List.of());
    }

    /** Kopiert alle Test-Schemas nach {@code target}, für Tests, die dort neue Versionen ablegen. */
    public static Path copySchemas(Path target) throws IOException {
        try (Stream<Path> entries = Files.walk(SCHEMAS)) {
            for (Path entry : entries.filter(e -> !e.equals(SCHEMAS)).toList()) {
                Files.copy(entry, target.resolve(SCHEMAS.relativize(entry).toString()));
            }
        }
        return target;
    }

    public static ObjectNode stored() {
        return (ObjectNode) Json.parse(STORED);
    }
}

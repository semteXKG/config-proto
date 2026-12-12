package com.example.configproto;

import com.example.configproto.engine.Json;
import com.example.configproto.engine.SchemaRegistry;
import com.example.configproto.schema.SchemaDirectory;
import com.example.configproto.schema.SchemaJson;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.List;

/** Gemeinsame Testdaten aus SPEC.md. */
public final class Fixtures {

    /** Gespeicherter Ausgangszustand (v3) aus SPEC.md. */
    public static final String STORED = """
            {"name":"Sensor Halle 3","url":"http://10.0.4.12:8080","profile":"PERF","timeoutMs":30000,
             "labels":[{"id":"l1","key":"zone","value":"A"},{"id":"l2","key":"owner","value":"ops"}]}""";

    private Fixtures() {
    }

    /** Beispiel-Schema v1–v3 aus SPEC.md, aus den JSON-Dateien in {@code src/test/resources/schemas}. */
    public static SchemaRegistry registry() {
        return new SchemaRegistry(SchemaJson.toVersions(
                new SchemaDirectory(Path.of("src/test/resources/schemas")).load()), List.of());
    }

    public static ObjectNode stored() {
        return (ObjectNode) Json.parse(STORED);
    }
}

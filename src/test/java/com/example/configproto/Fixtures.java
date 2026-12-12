package com.example.configproto;

import com.example.configproto.engine.Json;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Gemeinsame Testdaten aus SPEC.md. */
public final class Fixtures {

    /** Gespeicherter Ausgangszustand (v3) aus SPEC.md. */
    public static final String STORED = """
            {"name":"Sensor Halle 3","url":"http://10.0.4.12:8080","profile":"PERF","timeoutMs":30000,
             "labels":[{"id":"l1","key":"zone","value":"A"},{"id":"l2","key":"owner","value":"ops"}]}""";

    private Fixtures() {
    }

    public static ObjectNode stored() {
        return (ObjectNode) Json.parse(STORED);
    }
}

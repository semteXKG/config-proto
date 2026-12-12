package com.example.configproto.api;

import com.example.configproto.engine.Migration;
import java.util.Objects;

/**
 * Eigene Migration in Java für ein Schema. Als Bean registrieren, wenn ein Schritt sich nicht in JSON ausdrücken lässt.
 *
 * @param schema ID des Schemas, zu dem sie gehört
 */
public record SchemaMigration(String schema, Migration migration) {

    public SchemaMigration {
        Objects.requireNonNull(schema, "schema");
        Objects.requireNonNull(migration, "migration");
    }
}

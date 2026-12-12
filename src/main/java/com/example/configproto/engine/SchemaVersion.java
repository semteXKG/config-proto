package com.example.configproto.engine;

import java.util.List;
import java.util.Optional;

/** Eine Schema-Version mit allen in ihr sichtbaren Feldern. */
public record SchemaVersion(int number, boolean major, List<FieldDeclaration> fields) {

    public SchemaVersion {
        fields = List.copyOf(fields);
    }

    public Optional<FieldDeclaration> field(String name) {
        return fields.stream().filter(f -> f.name().equals(name)).findFirst();
    }

    public boolean has(String name) {
        return field(name).isPresent();
    }
}

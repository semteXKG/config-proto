package com.example.configproto.engine;

import java.util.List;

/** Schema-Deklarationen verletzen die Prüfregeln. Wird beim Start geworfen und verhindert ihn. */
public class SchemaDefinitionException extends RuntimeException {

    private final List<String> errors;

    public SchemaDefinitionException(List<String> errors) {
        super("Ungültige Schema-Deklarationen:\n  - " + String.join("\n  - ", errors));
        this.errors = List.copyOf(errors);
    }

    public List<String> errors() {
        return errors;
    }
}

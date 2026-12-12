package com.example.configproto.engine;

/** Eine Umrechnung zwischen zwei Versionen ist an einem konkreten Dokument gescheitert (HTTP 422). */
public class MigrationException extends ConfigException {

    private final Violation violation;

    /** @param field Feld, das gesetzt werden sollte */
    public MigrationException(String field, String reason) {
        super(field + ": " + reason);
        this.violation = new Violation(field, reason);
    }

    public Violation violation() {
        return violation;
    }
}

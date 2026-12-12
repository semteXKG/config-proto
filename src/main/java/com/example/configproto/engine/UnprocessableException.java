package com.example.configproto.engine;

import java.util.List;

/** Validierung oder Fidelity-Check fehlgeschlagen (HTTP 422). Pfade sind in der Client-Version vK. */
public class UnprocessableException extends ConfigException {

    public enum Kind { VALIDATION, FIDELITY }

    private final Kind kind;
    private final List<Violation> violations;

    public UnprocessableException(Kind kind, List<Violation> violations) {
        super((kind == Kind.FIDELITY ? "Fidelity-Check fehlgeschlagen: " : "Validierung fehlgeschlagen: ")
                + violations);
        this.kind = kind;
        this.violations = List.copyOf(violations);
    }

    public static UnprocessableException validation(String path, String message) {
        return new UnprocessableException(Kind.VALIDATION, List.of(new Violation(path, message)));
    }

    public Kind kind() {
        return kind;
    }

    public List<Violation> violations() {
        return violations;
    }
}

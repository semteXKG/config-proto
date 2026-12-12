package com.example.configproto.engine;

import java.util.List;

/** Mindestens eine Op kollidiert mit einer parallelen Änderung (HTTP 409). */
public class ConflictException extends ConfigException {

    private final List<Conflict> conflicts;

    public ConflictException(List<Conflict> conflicts) {
        super("Konflikt mit paralleler Änderung an " + conflicts.stream().map(c -> c.path().toString()).toList());
        this.conflicts = List.copyOf(conflicts);
    }

    public List<Conflict> conflicts() {
        return conflicts;
    }
}

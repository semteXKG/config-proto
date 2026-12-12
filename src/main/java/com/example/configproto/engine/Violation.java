package com.example.configproto.engine;

/** Ein Validierungs- oder Fidelity-Fehler. {@code path} ist ein Pfad in der Client-Version vK. */
public record Violation(String path, String message) {

    @Override
    public String toString() {
        return (path.isEmpty() ? "<root>" : path) + ": " + message;
    }
}

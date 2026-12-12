package com.example.configproto.engine;

public enum ConflictPolicy {
    /** Konflikte führen zu 409 (Default). */
    REJECT,
    /** Bei Konflikt bleibt der gespeicherte Wert; der Konflikt wird gemeldet. */
    STORED_WINS,
    /** Bei Konflikt gewinnt der Client-Wert; der Konflikt wird gemeldet. */
    CLIENT_WINS
}

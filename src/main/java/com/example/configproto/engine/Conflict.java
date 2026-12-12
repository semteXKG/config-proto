package com.example.configproto.engine;

import com.fasterxml.jackson.databind.JsonNode;

/** Konflikt einer Op: gespeichert ist weder {@code from} noch {@code to}. Pfad in der neuesten Version. */
public record Conflict(DocPath path, JsonNode from, JsonNode to, JsonNode stored) {

    public Conflict {
        from = Json.orMissing(from);
        to = Json.orMissing(to);
        stored = Json.orMissing(stored);
    }
}

package com.example.configproto.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;

/** Eine Diff-Operation {@code {path, op: set|del, from, to}}. Fehlende Werte sind {@link MissingNode}. */
public record Op(DocPath path, Kind kind, JsonNode from, JsonNode to) {

    public enum Kind { SET, DEL }

    public Op {
        from = Json.orMissing(from);
        to = Json.orMissing(to);
    }

    public static Op set(DocPath path, JsonNode from, JsonNode to) {
        return new Op(path, Kind.SET, from, to);
    }

    public static Op del(DocPath path, JsonNode from) {
        return new Op(path, Kind.DEL, from, MissingNode.getInstance());
    }

    @Override
    public String toString() {
        return kind + " " + path + ": " + Json.render(from) + " -> " + Json.render(to);
    }
}

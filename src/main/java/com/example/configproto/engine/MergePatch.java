package com.example.configproto.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * JSON Merge Patch (RFC 7396) mit einer Abweichung: {@code null} entfernt das Feld nicht, sondern bleibt als
 * explizites {@code null} stehen. Das Ergebnis wird wie ein PUT behandelt, und dort heißt „fehlt“
 * „unverändert“, während {@code null} „löschen“ heißt – so geht die Löschabsicht nicht verloren.
 */
public final class MergePatch {

    private MergePatch() {
    }

    public static JsonNode applyMarkingDeletes(JsonNode target, JsonNode patch) {
        if (patch == null || !patch.isObject()) {
            return patch == null ? NullNode.getInstance() : patch.deepCopy();
        }
        ObjectNode result = target != null && target.isObject() ? ((ObjectNode) target).deepCopy() : Json.object();
        patch.properties().forEach(entry -> {
            JsonNode value = entry.getValue();
            if (value.isNull()) {
                result.set(entry.getKey(), NullNode.getInstance());
            } else if (value.isObject()) {
                result.set(entry.getKey(), applyMarkingDeletes(result.get(entry.getKey()), value));
            } else {
                result.set(entry.getKey(), value.deepCopy());
            }
        });
        return result;
    }
}

package com.example.configproto.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;

/** Kleine Helfer rund um Jackson-Bäume. "Fehlt" wird überall als {@link MissingNode} dargestellt. */
public final class Json {

    public static final ObjectMapper MAPPER = new ObjectMapper();

    /** Zahlen werden nach Wert verglichen (1 == 1.0, IntNode == LongNode), alles andere strukturell. */
    private static final Comparator<JsonNode> VALUE_COMPARATOR = (a, b) -> {
        if (a.isNumber() && b.isNumber()) {
            return a.decimalValue().compareTo(b.decimalValue());
        }
        return a.equals(b) ? 0 : 1;
    };

    private Json() {
    }

    public static ObjectNode object() {
        return JsonNodeFactory.instance.objectNode();
    }

    public static ArrayNode array() {
        return JsonNodeFactory.instance.arrayNode();
    }

    public static JsonNode parse(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Ungültiges JSON: " + e.getOriginalMessage(), e);
        }
    }

    public static JsonNode orMissing(JsonNode node) {
        return node == null ? MissingNode.getInstance() : node;
    }

    public static boolean isAbsent(JsonNode node) {
        return node == null || node.isMissingNode();
    }

    /** Semantische Gleichheit zweier Werte; zwei fehlende Werte sind gleich. */
    public static boolean same(JsonNode a, JsonNode b) {
        if (isAbsent(a) || isAbsent(b)) {
            return isAbsent(a) && isAbsent(b);
        }
        return a.equals(VALUE_COMPARATOR, b);
    }

    /** Die ID eines Array-Elements als Text, oder {@code null}, wenn es keine skalare {@code id} hat. */
    public static String idOf(JsonNode element) {
        if (element == null || !element.isObject()) {
            return null;
        }
        JsonNode id = element.get("id");
        return id != null && id.isValueNode() && !id.isNull() ? id.asText() : null;
    }

    /** Ein Array, dessen Elemente alle Objekte mit eindeutiger {@code id} sind (leeres Array zählt dazu). */
    public static boolean isIdArray(JsonNode node) {
        if (node == null || !node.isArray()) {
            return false;
        }
        Set<String> seen = new HashSet<>();
        for (JsonNode element : node) {
            String id = idOf(element);
            if (id == null || !seen.add(id)) {
                return false;
            }
        }
        return true;
    }

    public static int indexOfId(JsonNode array, String id) {
        if (array == null || !array.isArray()) {
            return -1;
        }
        for (int i = 0; i < array.size(); i++) {
            if (id.equals(idOf(array.get(i)))) {
                return i;
            }
        }
        return -1;
    }

    public static JsonNode findById(JsonNode array, String id) {
        int idx = indexOfId(array, id);
        return idx >= 0 ? array.get(idx) : null;
    }

    public static String render(JsonNode node) {
        return isAbsent(node) ? "<fehlt>" : node.toString();
    }
}

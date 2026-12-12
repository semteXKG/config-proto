package com.example.configproto.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Strukturelles Diff zweier Dokumente.
 * <ul>
 *   <li>Objekte: rekursiv über die Vereinigung der Keys.</li>
 *   <li>Arrays, deren Elemente alle eine {@code id} haben: pro Element über die ID ({@code [id=x]}).</li>
 *   <li>Alle anderen Arrays und Skalare: atomar.</li>
 * </ul>
 */
public final class JsonDiff {

    private JsonDiff() {
    }

    public static List<Op> diff(JsonNode a, JsonNode b) {
        List<Op> ops = new ArrayList<>();
        diff(DocPath.ROOT, Json.orMissing(a), Json.orMissing(b), ops);
        return ops;
    }

    public static Set<DocPath> paths(List<Op> ops) {
        Set<DocPath> paths = new LinkedHashSet<>();
        ops.forEach(op -> paths.add(op.path()));
        return paths;
    }

    private static void diff(DocPath path, JsonNode a, JsonNode b, List<Op> out) {
        if (Json.same(a, b)) {
            return;
        }
        if (a.isObject() && b.isObject()) {
            Set<String> keys = new LinkedHashSet<>();
            a.fieldNames().forEachRemaining(keys::add);
            b.fieldNames().forEachRemaining(keys::add);
            for (String key : keys) {
                diff(path.field(key), a.path(key), b.path(key), out);
            }
            return;
        }
        if (Json.isIdArray(a) && Json.isIdArray(b)) {
            Map<String, JsonNode> left = byId(a);
            Map<String, JsonNode> right = byId(b);
            Set<String> ids = new LinkedHashSet<>(left.keySet());
            ids.addAll(right.keySet());
            for (String id : ids) {
                diff(path.id(id), left.getOrDefault(id, MissingNode.getInstance()),
                        right.getOrDefault(id, MissingNode.getInstance()), out);
            }
            return;
        }
        out.add(b.isMissingNode() ? Op.del(path, a) : Op.set(path, a, b));
    }

    private static Map<String, JsonNode> byId(JsonNode array) {
        Map<String, JsonNode> map = new LinkedHashMap<>();
        array.forEach(e -> map.put(Json.idOf(e), e));
        return map;
    }
}

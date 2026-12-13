package com.example.configproto.engine;

import com.example.configproto.engine.DocPath.Field;
import com.example.configproto.engine.DocPath.Id;
import com.example.configproto.engine.DocPath.Segment;
import com.example.configproto.engine.FieldType.EnumType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Wendet ein Delta (in vN) auf den gespeicherten Stand an und klassifiziert dabei jede Op.
 *
 * <p>Verglichen wird mit den <em>effektiven</em> Werten (vN-normalisiert, d.h. mit Defaults), weil auch
 * {@code from} aus einem normalisierten Dokument stammt. Geschrieben wird aber in eine Kopie des rohen
 * gespeicherten Dokuments, damit nicht materialisierte Defaults nicht nebenbei gespeichert werden.
 *
 * <p>Pro Op, mit {@code s = stored[path]}, {@code r = rev[path]} (echte Basis des Clients in vN):
 * <ol>
 *   <li>{@code s == to}: idempotent, nichts zu tun.</li>
 *   <li>{@code s != r} und {@code s != from}: parallele Änderung → Konflikt (Policy entscheidet).</li>
 *   <li>{@code s == r}, aber {@code r != from}: niemand hat parallel geändert, aber die Lens hat die Basis
 *       nicht verlustfrei durch vK transportiert. Die Op würde Information überschreiben, die der Client nie
 *       gesehen hat → Fidelity-Fehler (422), kein Konflikt. Ausnahme: {@code overwritable} erlaubt es, weil der
 *       Client den ganzen Wert bewusst ersetzt (Enum-Felder). Ist gar nichts gespeichert (der Unterschied kommt
 *       nur aus verschiedenen Defaults), gibt es auch nichts zu verlieren, außer der neue Wert wurde aus
 *       {@link EnumType#UNKNOWN} berechnet.</li>
 *   <li>sonst: anwenden.</li>
 * </ol>
 */
public final class DeltaApplier {

    public record Outcome(ObjectNode result, List<Conflict> conflicts, List<Conflict> resolved, List<Op> lossy,
                          boolean storedWon) {
    }

    private DeltaApplier() {
    }

    public static Outcome apply(List<Op> delta, JsonNode stored, JsonNode storedEffective, JsonNode baseEffective,
                                ConflictPolicy policy, Predicate<DocPath> overwritable) {
        ObjectNode result = stored != null && stored.isObject() ? ((ObjectNode) stored).deepCopy() : Json.object();
        List<Conflict> conflicts = new ArrayList<>();
        List<Conflict> resolved = new ArrayList<>();
        List<Op> lossy = new ArrayList<>();
        boolean storedWon = false;

        for (Op op : delta) {
            JsonNode s = op.path().get(storedEffective);
            JsonNode r = op.path().get(baseEffective);
            if (Json.same(s, op.to())) {
                continue;
            }
            boolean concurrent = !Json.same(s, r);
            boolean fromUnknown = madeFromUnknown(op) && !Json.same(r, op.from());
            if (concurrent && !Json.same(s, op.from())) {
                Conflict conflict = new Conflict(op.path(), op.from(), op.to(), s);
                switch (policy) {
                    case REJECT -> conflicts.add(conflict);
                    case STORED_WINS -> {
                        resolved.add(conflict);
                        storedWon = true;
                    }
                    case CLIENT_WINS -> {
                        if (fromUnknown) {
                            lossy.add(op); // kein Wert des Clients, sondern aus dem Platzhalter berechnet
                        } else {
                            resolved.add(conflict);
                            write(result, op, storedEffective);
                        }
                    }
                }
                continue;
            }
            boolean nothingStored = stored == null || Json.isAbsent(op.path().get(stored));
            if (!concurrent && (!nothingStored || fromUnknown) && !Json.same(r, op.from()) && !overwritable.test(op.path())) {
                lossy.add(op);
                continue;
            }
            write(result, op, storedEffective);
        }
        return new Outcome(result, conflicts, resolved, lossy, storedWon);
    }

    /** Z.B. ein Text aus einer Vorlage, die ein Enum-Feld mit einem für den Client unbekannten Wert einsetzt. */
    private static boolean madeFromUnknown(Op op) {
        return op.kind() != Op.Kind.DEL && op.to().toString().contains(EnumType.UNKNOWN);
    }

    private static void write(ObjectNode root, Op op, JsonNode effective) {
        if (op.kind() == Op.Kind.DEL) {
            remove(root, op.path());
        } else {
            set(root, op.path(), op.to().deepCopy(), effective);
        }
    }

    private static void set(ObjectNode root, DocPath path, JsonNode value, JsonNode effective) {
        if (path.isRoot()) {
            throw new IllegalArgumentException("Die Wurzel kann nicht per Op ersetzt werden");
        }
        List<Segment> segments = path.segments();
        JsonNode container = root;
        for (int i = 0; i < segments.size() - 1; i++) {
            boolean nextIsElement = segments.get(i + 1) instanceof Id;
            JsonNode seed = path.prefix(i + 1).get(effective);
            container = child(container, segments.get(i), nextIsElement, seed, path);
        }
        switch (path.last()) {
            case Field f -> asObject(container, path).set(f.name(), value);
            case Id id -> {
                ArrayNode array = asArray(container, path);
                int idx = Json.indexOfId(array, id.id());
                if (idx >= 0) {
                    array.set(idx, value);
                } else {
                    array.add(value);
                }
            }
        }
    }

    /** Kind-Container holen oder anlegen; neu angelegte Container starten mit dem effektiven Wert (Default). */
    private static JsonNode child(JsonNode container, Segment segment, boolean wantArray, JsonNode seed,
                                  DocPath path) {
        return switch (segment) {
            case Field f -> {
                ObjectNode obj = asObject(container, path);
                JsonNode child = obj.get(f.name());
                if (child == null || child.isNull()) {
                    child = wantArray
                            ? (seed.isArray() ? seed.deepCopy() : Json.array())
                            : (seed.isObject() ? seed.deepCopy() : Json.object());
                    obj.set(f.name(), child);
                }
                yield child;
            }
            case Id id -> {
                ArrayNode array = asArray(container, path);
                int idx = Json.indexOfId(array, id.id());
                if (idx >= 0) {
                    yield array.get(idx);
                }
                ObjectNode element = seed.isObject() ? (ObjectNode) seed.deepCopy() : Json.object().put("id", id.id());
                array.add(element);
                yield element;
            }
        };
    }

    private static void remove(ObjectNode root, DocPath path) {
        JsonNode parent = path.parent().get(root);
        switch (path.last()) {
            case Field f -> {
                if (parent instanceof ObjectNode obj) {
                    obj.remove(f.name());
                }
            }
            case Id id -> {
                if (parent instanceof ArrayNode array) {
                    int idx = Json.indexOfId(array, id.id());
                    if (idx >= 0) {
                        array.remove(idx);
                    }
                }
            }
        }
    }

    private static ObjectNode asObject(JsonNode node, DocPath path) {
        if (node instanceof ObjectNode obj) {
            return obj;
        }
        throw UnprocessableException.validation(path.toString(), "Pfad nicht anwendbar: Objekt erwartet");
    }

    private static ArrayNode asArray(JsonNode node, DocPath path) {
        if (node instanceof ArrayNode array) {
            return array;
        }
        throw UnprocessableException.validation(path.toString(), "Pfad nicht anwendbar: Array erwartet");
    }
}

package com.example.configproto.engine;

import com.example.configproto.engine.FieldType.ArrayType;
import com.example.configproto.engine.FieldType.EnumType;
import com.example.configproto.engine.FieldType.ObjectType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Normalisierung in einer Schema-Version.
 *
 * <ul>
 *   <li>{@link #normalize}: Lesesicht – {@code null} und fehlend sind gleich, statische Defaults werden
 *       eingesetzt.</li>
 *   <li>{@link #normalizeWrite}: Schreibsicht – ein weggelassenes Feld bedeutet „unverändert“ (Wert aus base'),
 *       explizites {@code null} bedeutet „löschen“ (nur bei optionalen Feldern; danach greift der Default).
 *       {@link EnumType#UNKNOWN} in einem Enum-Feld der obersten Ebene zählt als weggelassen. Unbekannte Felder
 *       werden gemeldet statt still verworfen.</li>
 * </ul>
 */
public final class Normalizer {

    private Normalizer() {
    }

    public static ObjectNode normalize(JsonNode doc, List<FieldDeclaration> fields) {
        ObjectNode out = doc != null && doc.isObject() ? ((ObjectNode) doc).deepCopy() : Json.object();
        normalizeObject(out, fields);
        return out;
    }

    private static void normalizeObject(ObjectNode obj, List<FieldDeclaration> fields) {
        List<String> nulls = new ArrayList<>();
        obj.properties().forEach(e -> {
            if (e.getValue().isNull()) {
                nulls.add(e.getKey());
            }
        });
        obj.remove(nulls);
        for (FieldDeclaration f : fields) {
            JsonNode value = obj.get(f.name());
            if (value != null) {
                normalizeNested(value, f.type());
            }
        }
        applyDefaults(obj, fields);
    }

    private static void normalizeNested(JsonNode value, FieldType type) {
        if (type instanceof ObjectType ot && value instanceof ObjectNode o) {
            normalizeObject(o, ot.fields());
        } else if (type instanceof ArrayType at && value instanceof ArrayNode a) {
            a.forEach(element -> normalizeNested(element, at.element()));
        }
    }

    public static ObjectNode normalizeWrite(JsonNode written, JsonNode base, List<FieldDeclaration> fields,
                                            List<Violation> violations) {
        JsonNode known = written;
        if (written instanceof ObjectNode object) {
            known = object.deepCopy().without(fields.stream().filter(f -> Validator.isUnknown(written, f))
                    .map(FieldDeclaration::name).toList());
        }
        return normalizeWriteObject(known, base, fields, DocPath.ROOT, violations);
    }

    private static ObjectNode normalizeWriteObject(JsonNode written, JsonNode base, List<FieldDeclaration> fields,
                                                   DocPath at, List<Violation> violations) {
        ObjectNode result = Json.object();
        if (!written.isObject()) {
            violations.add(new Violation(at.toString(), "Objekt erwartet"));
            return result;
        }
        Map<String, FieldDeclaration> byName = fields.stream()
                .collect(Collectors.toMap(FieldDeclaration::name, Function.identity()));
        written.fieldNames().forEachRemaining(name -> {
            if (!byName.containsKey(name)) {
                violations.add(new Violation(at.field(name).toString(),
                        "in dieser Schema-Version unbekanntes Feld"));
            }
        });
        for (FieldDeclaration f : fields) {
            JsonNode w = written.get(f.name());
            JsonNode b = base != null && base.isObject() ? base.get(f.name()) : null;
            DocPath path = at.field(f.name());
            if (w == null) {
                if (b != null && !b.isNull()) {
                    result.set(f.name(), b.deepCopy());
                }
            } else if (w.isNull()) {
                if (f.required()) {
                    violations.add(new Violation(path.toString(), "Pflichtfeld kann nicht gelöscht werden"));
                }
            } else {
                result.set(f.name(), normalizeWriteValue(w, b, f.type(), path, violations));
            }
        }
        applyDefaults(result, fields);
        return result;
    }

    private static JsonNode normalizeWriteValue(JsonNode w, JsonNode b, FieldType type, DocPath at,
                                                List<Violation> violations) {
        if (type instanceof ObjectType ot && w.isObject()) {
            return normalizeWriteObject(w, b, ot.fields(), at, violations);
        }
        if (type instanceof ArrayType arrayType && arrayType.element() instanceof ObjectType et && w.isArray()) {
            ArrayNode out = Json.array();
            for (JsonNode element : w) {
                if (!element.isObject()) {
                    out.add(element.deepCopy());
                    continue;
                }
                String id = Json.idOf(element);
                JsonNode baseElement = id != null ? Json.findById(b, id) : null;
                out.add(normalizeWriteObject(element, baseElement, et.fields(), id != null ? at.id(id) : at,
                        violations));
            }
            return out;
        }
        return w.deepCopy();
    }

    private static void applyDefaults(ObjectNode obj, List<FieldDeclaration> fields) {
        for (FieldDeclaration f : fields) {
            if (!obj.has(f.name()) && f.defaultSpec() instanceof DefaultSpec.Static s) {
                obj.set(f.name(), s.value());
            }
        }
    }
}

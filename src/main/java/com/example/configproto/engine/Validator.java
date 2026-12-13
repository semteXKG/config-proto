package com.example.configproto.engine;

import com.example.configproto.engine.FieldType.ArrayType;
import com.example.configproto.engine.FieldType.EnumType;
import com.example.configproto.engine.FieldType.IntType;
import com.example.configproto.engine.FieldType.ObjectType;
import com.example.configproto.engine.FieldType.StringType;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Prüft ein Dokument gegen die Felder einer Schema-Version. */
public final class Validator {

    private Validator() {
    }

    public static List<Violation> validate(JsonNode doc, List<FieldDeclaration> fields) {
        List<Violation> out = new ArrayList<>();
        validateObject(doc, fields, DocPath.ROOT, out);
        return out;
    }

    /**
     * Wie {@link #validate}, aber für die Sicht einer älteren Version: Enum-Felder der obersten Ebene dürfen
     * {@link EnumType#UNKNOWN} enthalten.
     */
    public static List<Violation> validateView(JsonNode doc, List<FieldDeclaration> fields) {
        List<Violation> out = validate(doc, fields);
        Set<String> unknown = fields.stream().filter(f -> isUnknown(doc, f)).map(FieldDeclaration::name)
                .collect(Collectors.toSet());
        out.removeIf(v -> unknown.contains(v.path()));
        return out;
    }

    /** Ob das Feld ein Enum ist und {@code doc} dafür {@link EnumType#UNKNOWN} enthält. */
    static boolean isUnknown(JsonNode doc, FieldDeclaration field) {
        return field.type() instanceof EnumType && EnumType.UNKNOWN.equals(doc.path(field.name()).textValue());
    }

    private static void validateObject(JsonNode node, List<FieldDeclaration> fields, DocPath at,
                                       List<Violation> out) {
        if (node == null || !node.isObject()) {
            out.add(violation(at, "Objekt erwartet"));
            return;
        }
        Set<String> known = fields.stream().map(FieldDeclaration::name).collect(Collectors.toSet());
        node.fieldNames().forEachRemaining(name -> {
            if (!known.contains(name)) {
                out.add(violation(at.field(name), "unbekanntes Feld"));
            }
        });
        for (FieldDeclaration f : fields) {
            JsonNode value = node.get(f.name());
            if (value == null || value.isNull()) {
                if (f.required()) {
                    out.add(violation(at.field(f.name()), "Pflichtfeld fehlt"));
                }
                continue;
            }
            validateValue(value, f.type(), at.field(f.name()), out);
        }
    }

    private static void validateValue(JsonNode value, FieldType type, DocPath at, List<Violation> out) {
        switch (type) {
            case StringType s -> {
                if (!value.isTextual()) {
                    out.add(violation(at, "String erwartet"));
                }
            }
            case IntType i -> {
                if (!value.isIntegralNumber() || !value.canConvertToInt()) {
                    out.add(violation(at, "Ganzzahl erwartet"));
                }
            }
            case EnumType e -> {
                if (!value.isTextual() || !e.values().contains(value.asText())) {
                    out.add(violation(at, "erlaubte Werte: " + e.values()));
                }
            }
            case ObjectType o -> validateObject(value, o.fields(), at, out);
            case ArrayType a -> {
                if (!value.isArray()) {
                    out.add(violation(at, "Array erwartet"));
                    return;
                }
                Set<String> ids = new HashSet<>();
                for (JsonNode element : value) {
                    String id = Json.idOf(element);
                    if (id != null && !ids.add(id)) {
                        out.add(violation(at.id(id), "doppelte id"));
                    }
                    validateValue(element, a.element(), id != null ? at.id(id) : at, out);
                }
            }
        }
    }

    private static Violation violation(DocPath path, String message) {
        return new Violation(path.toString(), message);
    }
}

package com.example.configproto.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pfad in einem Dokument, z.B. {@code labels[id=l2].value}. Elemente von Arrays mit IDs werden über die ID
 * adressiert, nie über den Index.
 */
public record DocPath(List<Segment> segments) {

    public sealed interface Segment permits Field, Id {
    }

    public record Field(String name) implements Segment {
    }

    public record Id(String id) implements Segment {
    }

    public static final DocPath ROOT = new DocPath(List.of());

    private static final Pattern TOKEN = Pattern.compile("\\.?([^.\\[\\]]+)|\\[id=([^\\]]+)]");

    public DocPath {
        segments = List.copyOf(segments);
    }

    public DocPath field(String name) {
        return append(new Field(name));
    }

    public DocPath id(String id) {
        return append(new Id(id));
    }

    private DocPath append(Segment segment) {
        List<Segment> next = new ArrayList<>(segments);
        next.add(segment);
        return new DocPath(next);
    }

    public boolean isRoot() {
        return segments.isEmpty();
    }

    public Segment last() {
        return segments.get(segments.size() - 1);
    }

    public DocPath parent() {
        return new DocPath(segments.subList(0, segments.size() - 1));
    }

    public DocPath prefix(int length) {
        return new DocPath(segments.subList(0, length));
    }

    /** Name des obersten Feldes, oder {@code null} für die Wurzel. */
    public String topLevelField() {
        return !isRoot() && segments.get(0) instanceof Field f ? f.name() : null;
    }

    public boolean startsWith(DocPath other) {
        return other.segments.size() <= segments.size()
                && segments.subList(0, other.segments.size()).equals(other.segments);
    }

    /** Wert an diesem Pfad, oder {@link MissingNode}. Liefert den echten Knoten, keine Kopie. */
    public JsonNode get(JsonNode root) {
        JsonNode current = Json.orMissing(root);
        for (Segment segment : segments) {
            current = switch (segment) {
                case Field f -> current.isObject() ? Json.orMissing(current.get(f.name())) : MissingNode.getInstance();
                case Id i -> Json.orMissing(Json.findById(current, i.id()));
            };
            if (current.isMissingNode()) {
                return current;
            }
        }
        return current;
    }

    public static DocPath parse(String text) {
        DocPath path = ROOT;
        Matcher m = TOKEN.matcher(text);
        int pos = 0;
        while (pos < text.length() && m.find(pos) && m.start() == pos) {
            path = m.group(1) != null ? path.field(m.group(1)) : path.id(m.group(2));
            pos = m.end();
        }
        if (pos != text.length()) {
            throw new IllegalArgumentException("Ungültiger Pfad: " + text);
        }
        return path;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        for (Segment segment : segments) {
            switch (segment) {
                case Field f -> {
                    if (!sb.isEmpty()) {
                        sb.append('.');
                    }
                    sb.append(f.name());
                }
                case Id i -> sb.append("[id=").append(i.id()).append(']');
            }
        }
        return sb.toString();
    }
}

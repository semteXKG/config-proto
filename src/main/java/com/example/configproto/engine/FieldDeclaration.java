package com.example.configproto.engine;

import com.example.configproto.engine.DownSpec.DownKind;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Kompatibilitätsdeklaration eines Feldes als Daten (siehe SPEC.md, Abschnitt Schema-Modell).
 *
 * @param replaces        Felder der Vorgängerversion, die dieses Feld ersetzt (z.B. {@code url} ersetzt
 *                        {@code host} und {@code port}). Daraus werden u.a. 422-Pfade nach vK zurückgemappt.
 * @param enumDownMapping für Enum-Felder: Abbildung jedes neuen Werts auf einen Wert der Vorgängerversion.
 *                        Die Engine leitet daraus die Migration in beide Richtungen ab.
 * @param enumUpMapping   alter Wert → neuer Wert, nur nötig, wo sich {@code enumDownMapping} nicht eindeutig
 *                        umkehren lässt.
 * @param enumOverwritableFromOlder für Enum-Felder: Darf ein alter Client einen gespeicherten Wert, den er nicht
 *                        kennt und nur als Ersatzwert sieht, durch einen anderen ersetzen oder löschen? Es gilt die
 *                        Deklaration der neuesten Version.
 */
public record FieldDeclaration(
        String name,
        FieldType type,
        int since,
        Presence presence,
        DefaultSpec defaultSpec,
        boolean materializeDefault,
        DownSpec down,
        boolean creatableFromOlder,
        List<String> replaces,
        Map<String, String> enumDownMapping,
        Map<String, String> enumUpMapping,
        boolean enumOverwritableFromOlder) {

    public FieldDeclaration {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(presence, "presence");
        Objects.requireNonNull(defaultSpec, "defaultSpec");
        Objects.requireNonNull(down, "down");
        replaces = List.copyOf(replaces);
        enumDownMapping = Map.copyOf(enumDownMapping);
        enumUpMapping = Map.copyOf(enumUpMapping);
    }

    public boolean required() {
        return presence == Presence.REQUIRED;
    }

    public static Builder field(String name, FieldType type) {
        return new Builder(name, type);
    }

    public static final class Builder {
        private final String name;
        private final FieldType type;
        private int since = 1;
        private Presence presence = Presence.OPTIONAL;
        private DefaultSpec defaultSpec = DefaultSpec.NONE;
        private boolean materializeDefault;
        private DownSpec down = DownSpec.drop();
        private boolean creatableFromOlder = true;
        private List<String> replaces = List.of();
        private Map<String, String> enumDownMapping = Map.of();
        private Map<String, String> enumUpMapping = Map.of();
        private boolean enumOverwritableFromOlder = true;

        private Builder(String name, FieldType type) {
            this.name = name;
            this.type = type;
        }

        public Builder since(int version) {
            this.since = version;
            return this;
        }

        public Builder required() {
            this.presence = Presence.REQUIRED;
            return this;
        }

        public Builder optional() {
            this.presence = Presence.OPTIONAL;
            return this;
        }

        public Builder defaultStatic(JsonNode value) {
            this.defaultSpec = new DefaultSpec.Static(value);
            return this;
        }

        public Builder defaultStatic(int value) {
            return defaultStatic(IntNode.valueOf(value));
        }

        public Builder defaultStatic(String value) {
            return defaultStatic(TextNode.valueOf(value));
        }

        public Builder defaultDerived(String rule, String... sources) {
            this.defaultSpec = new DefaultSpec.Derived(List.of(sources), rule, null);
            return this;
        }

        /** Wert, den die Engine selbst aus der Vorlage berechnet, wenn er nicht gesetzt ist. */
        public Builder defaultDerived(Template template) {
            this.defaultSpec = new DefaultSpec.Derived(template);
            return this;
        }

        public Builder materializeDefault(boolean materialize) {
            this.materializeDefault = materialize;
            return this;
        }

        public Builder down(DownKind kind, String rule) {
            this.down = new DownSpec(kind, rule);
            return this;
        }

        public Builder down(DownKind kind, String rule, String pattern) {
            this.down = new DownSpec(kind, rule, pattern);
            return this;
        }

        public Builder creatableFromOlder(boolean creatable) {
            this.creatableFromOlder = creatable;
            return this;
        }

        public Builder replaces(String... fields) {
            this.replaces = List.of(fields);
            return this;
        }

        public Builder enumDownMapping(Map<String, String> mapping) {
            this.enumDownMapping = mapping;
            return this;
        }

        public Builder enumUpMapping(Map<String, String> mapping) {
            this.enumUpMapping = mapping;
            return this;
        }

        public Builder enumOverwritableFromOlder(boolean overwritable) {
            this.enumOverwritableFromOlder = overwritable;
            return this;
        }

        public FieldDeclaration build() {
            return new FieldDeclaration(name, type, since, presence, defaultSpec, materializeDefault, down,
                    creatableFromOlder, replaces, enumDownMapping, enumUpMapping, enumOverwritableFromOlder);
        }
    }
}

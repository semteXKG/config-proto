package com.example.configproto.engine;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** {@code default: none | static(value) | derived(rule)}. */
public sealed interface DefaultSpec {

    record None() implements DefaultSpec {
    }

    /** Fester Default. Wird beim Lesen und Normalisieren eingesetzt, gespeichert nur mit materializeDefault. */
    record Static(JsonNode value) implements DefaultSpec {
        public Static {
            value = value.deepCopy();
        }

        @Override
        public JsonNode value() {
            return value.deepCopy();
        }
    }

    /**
     * Abgeleiteter Wert aus anderen Feldern. Mit {@code template} rechnet die Engine selbst. Ohne steckt die
     * Berechnung in einer eigenen {@link Migration}, und {@code rule} beschreibt sie nur; {@code sources} steht
     * trotzdem hier, damit die Startprüfungen greifen können.
     */
    record Derived(List<String> sources, String rule, Template template) implements DefaultSpec {
        public Derived {
            sources = List.copyOf(sources);
        }

        public Derived(Template template) {
            this(template.sources(), template.text(), template);
        }
    }

    DefaultSpec NONE = new None();
}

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
     * Abgeleiteter Wert aus anderen Feldern. Die Berechnung selbst steckt in der {@link Migration}; hier steht
     * deklarativ, woraus abgeleitet wird, damit die Startprüfungen greifen können.
     */
    record Derived(List<String> sources, String rule) implements DefaultSpec {
        public Derived {
            sources = List.copyOf(sources);
        }
    }

    DefaultSpec NONE = new None();
}

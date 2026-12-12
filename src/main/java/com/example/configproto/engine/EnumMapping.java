package com.example.configproto.engine;

import com.example.configproto.engine.FieldType.EnumType;
import java.util.List;
import java.util.Optional;

/**
 * Werte-Abbildung zwischen einem Enum-Feld und seinem Vorgänger, abgeleitet aus {@code enumDownMapping} und
 * {@code enumUpMapping}. Deckt beide Fälle ab: Enum erweitert (gleiches Feld, gleiche Werte bleiben gleich) und
 * Enum-Feld ersetzt (jeder Wert braucht ein Mapping).
 */
record EnumMapping(FieldDeclaration field, EnumType oldType, EnumType newType, boolean sameField) {

    /** Neuer Wert → alter Wert; leer, wenn nicht deklariert. */
    Optional<String> down(String newValue) {
        String explicit = field.enumDownMapping().get(newValue);
        if (explicit != null) {
            return Optional.of(explicit);
        }
        return sameField && oldType.values().contains(newValue) ? Optional.of(newValue) : Optional.empty();
    }

    /** Alter Wert → neuer Wert; leer, wenn es keinen oder mehrere Kandidaten und kein enumUpMapping gibt. */
    Optional<String> up(String oldValue) {
        String explicit = field.enumUpMapping().get(oldValue);
        if (explicit != null) {
            return Optional.of(explicit);
        }
        if (sameField && newType.values().contains(oldValue)) {
            return Optional.of(oldValue);
        }
        List<String> candidates = sourcesOf(oldValue);
        return candidates.size() == 1 ? Optional.of(candidates.get(0)) : Optional.empty();
    }

    /** Alle neuen Werte, die beim down auf {@code oldValue} fallen. */
    List<String> sourcesOf(String oldValue) {
        return newType.values().stream().filter(v -> down(v).filter(oldValue::equals).isPresent()).toList();
    }

    /** Überlebt jeder neue Wert {@code up(down(v))}? */
    boolean isLossless() {
        return newType.values().stream().allMatch(v -> down(v).flatMap(this::up).filter(v::equals).isPresent());
    }
}

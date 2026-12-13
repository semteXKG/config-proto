package com.example.configproto.engine;

import com.example.configproto.engine.FieldType.EnumType;
import java.util.List;
import java.util.Optional;

/**
 * Werte-Abbildung zwischen einem Enum-Feld und seinem Vorgänger, abgeleitet aus {@code enumDownMapping} und
 * {@code enumUpMapping}. Deckt beide Fälle ab: Enum erweitert (gleiches Feld, gleiche Werte bleiben gleich) und
 * Enum-Feld ersetzt (jeder alte Wert braucht ein Mapping). Neue Werte ohne Mapping sieht die alte Version als
 * {@link EnumType#UNKNOWN}; zurück bleibt das unverändert, damit ein Write es als „nicht geändert“ erkennt.
 */
record EnumMapping(FieldDeclaration field, EnumType oldType, EnumType newType, boolean sameField) {

    /** Neuer Wert → alter Wert oder {@link EnumType#UNKNOWN}. */
    String down(String newValue) {
        String explicit = field.enumDownMapping().get(newValue);
        if (explicit != null) {
            return explicit;
        }
        return sameField && oldType.values().contains(newValue) ? newValue : EnumType.UNKNOWN;
    }

    /** Neue Werte, die die alte Version nicht unterscheiden kann und als {@link EnumType#UNKNOWN} sieht. */
    List<String> unknownToOlder() {
        return sourcesOf(EnumType.UNKNOWN);
    }

    /** Alter Wert → neuer Wert; leer, wenn es keinen oder mehrere Kandidaten und kein enumUpMapping gibt. */
    Optional<String> up(String oldValue) {
        if (oldValue.equals(EnumType.UNKNOWN)) {
            return Optional.of(oldValue);
        }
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
        return newType.values().stream().filter(v -> down(v).equals(oldValue)).toList();
    }

    /** Überlebt jeder neue Wert {@code up(down(v))}? */
    boolean isLossless() {
        return newType.values().stream().allMatch(v -> up(down(v)).filter(v::equals).isPresent());
    }
}

package com.example.configproto.engine;

import java.util.regex.Pattern;

/**
 * {@code down: drop | map(rule) | lossy} – was mit einem Feld passiert, wenn ein Dokument in die Version vor
 * {@code since} übersetzt wird.
 *
 * @param rule    Beschreibung für Menschen
 * @param pattern regulärer Ausdruck für den ganzen Textwert, der ihn auf die ersetzten Felder aufteilt: eine benannte
 *                Gruppe je Feld. {@code null}, wenn nicht nötig oder eigener Code das übernimmt.
 */
public record DownSpec(DownKind kind, String rule, String pattern) {

    public DownSpec {
        if (pattern != null) {
            Pattern.compile(pattern); // Fehler gleich bei der Deklaration melden
        }
    }

    public DownSpec(DownKind kind, String rule) {
        this(kind, rule, null);
    }

    public enum DownKind {
        /** Feld ist in der älteren Version unsichtbar (hidden). */
        DROP,
        /** Verlustfreie Abbildung auf Felder der älteren Version. */
        MAP,
        /** Abbildung mit Informationsverlust; nur in Major-Versionen erlaubt. */
        LOSSY
    }

    public static DownSpec drop() {
        return new DownSpec(DownKind.DROP, "entfernen");
    }
}

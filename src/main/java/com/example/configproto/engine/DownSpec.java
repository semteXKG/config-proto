package com.example.configproto.engine;

/**
 * {@code down: drop | map(rule) | lossy} – was mit einem Feld passiert, wenn ein Dokument in die Version vor
 * {@code since} übersetzt wird.
 */
public record DownSpec(DownKind kind, String rule) {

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

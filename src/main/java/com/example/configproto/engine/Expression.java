package com.example.configproto.engine;

import com.dashjoin.jsonata.JException;
import com.dashjoin.jsonata.Jsonata;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ausdruck in JSONata (https://jsonata.org) über ein ganzes Dokument. Fehlende Felder sind dort kein Fehler, sondern
 * ergeben nichts. Damit ein Tippfehler nicht genauso aussieht, ist der Zugriff auf ein Feld, das es in der Version gar
 * nicht gibt, hier ein Fehler.
 */
public record Expression(String source) {

    /** Migrationen müssen rein sein; diese Funktionen liefern jedes Mal etwas anderes. */
    private static final Pattern IMPURE = Pattern.compile("\\$(now|millis|random|shuffle)\\b");
    /** Fängt Endlosschleifen ab, die sonst die ganze App anhielten. */
    private static final long MAX_MILLIS = 5_000;
    private static final int MAX_DEPTH = 300;

    /** @throws IllegalArgumentException wenn der Ausdruck ungültig ist */
    public Expression {
        Matcher impure = IMPURE.matcher(source);
        if (impure.find()) {
            throw new IllegalArgumentException(impure.group() + " liefert jedes Mal etwas anderes und geht hier nicht");
        }
        try {
            Jsonata.jsonata(source);
        } catch (JException e) {
            throw new IllegalArgumentException("'" + source + "' ist ungültig (Zeichen " + e.getLocation() + "): "
                    + e.getMessage(), e);
        }
    }

    /**
     * @param fields alle Felder, die es in der Version von {@code doc} gibt
     * @return Ergebnis als Java-Wert, {@code null} wenn der Ausdruck nichts ergibt
     * @throws EvaluationException wenn der Ausdruck an diesem Dokument scheitert
     */
    Object evaluate(Map<String, Object> doc, Set<String> fields) {
        try {
            Jsonata compiled = Jsonata.jsonata(source); // nicht threadsicher, daher je Auswertung neu
            Jsonata.Frame frame = compiled.createFrame();
            frame.setRuntimeBounds(MAX_MILLIS, MAX_DEPTH);
            Object result = compiled.evaluate(new KnownFields(doc, fields), frame);
            return result == Jsonata.NULL_VALUE ? null : result;
        } catch (RuntimeException | StackOverflowError e) {
            throw new EvaluationException(unknownFieldIn(e).orElse(null), e);
        }
    }

    /** Probelauf ohne Daten: findet Tippfehler in Feldnamen, soweit sie nicht in einem ungenutzten Zweig stehen. */
    Optional<String> unknownField(Set<String> fields) {
        try {
            evaluate(Map.of(), fields);
            return Optional.empty();
        } catch (EvaluationException e) {
            return Optional.ofNullable(e.unknownField); // alles andere kann am leeren Dokument liegen
        }
    }

    private static Optional<String> unknownFieldIn(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof UnknownFieldException u) {
                return Optional.of(u.field);
            }
        }
        return Optional.empty();
    }

    static final class EvaluationException extends RuntimeException {

        private final String unknownField;

        private EvaluationException(String unknownField, Throwable cause) {
            super(unknownField != null ? "Feld '" + unknownField + "' gibt es dort nicht"
                    : cause instanceof StackOverflowError ? "zu tief verschachtelt" : cause.getMessage(), cause);
            this.unknownField = unknownField;
        }
    }

    private static final class UnknownFieldException extends RuntimeException {

        private final String field;

        private UnknownFieldException(String field) {
            super(field);
            this.field = field;
        }
    }

    private static final class KnownFields extends LinkedHashMap<String, Object> {

        private final transient Set<String> fields;

        private KnownFields(Map<String, Object> doc, Set<String> fields) {
            super(doc);
            this.fields = fields;
        }

        @Override
        public Object get(Object key) {
            if (!fields.contains(key)) {
                throw new UnknownFieldException(String.valueOf(key));
            }
            return super.get(key);
        }
    }
}

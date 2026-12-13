package com.example.configproto.engine;

import com.dashjoin.jsonata.Jsonata;
import com.example.configproto.engine.FieldType.ArrayType;
import com.example.configproto.engine.FieldType.EnumType;
import com.example.configproto.engine.FieldType.IntType;
import com.example.configproto.engine.FieldType.ObjectType;
import com.example.configproto.engine.FieldType.StringType;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Umrechnungen beim Schritt in eine Version, die sich nicht aus einer einzelnen Felddeklaration ergeben: aufteilen,
 * Typ ändern, umrechnen. Für das Übliche gibt es feste Schritte, die sich vollständig prüfen lassen, für alles andere
 * {@link Compute}.
 *
 * <p>Alle Schritte einer Richtung lesen das unveränderte Ausgangsdokument; ihre Reihenfolge spielt keine Rolle. Das
 * Ergebnis der festen Schritte wird in den Typ des Zielfelds umgewandelt. Geht das nicht, bleibt das Ziel leer. Beim
 * Schreiben macht der Fidelity-Check daraus einen Fehler (422), beim Hochladen eines Schemas {@link SchemaUpgrade}.
 *
 * @param up   von der vorigen Version in diese
 * @param down zurück
 */
public record MigrationSteps(List<Step> up, List<Step> down) {

    public static final MigrationSteps NONE = new MigrationSteps(List.of(), List.of());

    public MigrationSteps {
        up = List.copyOf(up);
        down = List.copyOf(down);
    }

    public sealed interface Step {

        /** Gelesene Felder, soweit sie ohne Ausführen feststehen. */
        Set<String> sources();

        Set<String> targets();

        /** Schreibt, was sich aus {@code source} ergibt, nach {@code out}. Verändert {@code source} nicht. */
        void run(ObjectNode source, SchemaVersion from, SchemaVersion to, ObjectNode out);

        /** Beschreibung für Menschen. */
        String describe();
    }

    /** Setzt ein Feld aus einer Vorlage. */
    public record Assign(String target, Template template) implements Step {

        @Override
        public Set<String> sources() {
            return Set.copyOf(template.sources());
        }

        @Override
        public Set<String> targets() {
            return Set.of(target);
        }

        @Override
        public void run(ObjectNode source, SchemaVersion from, SchemaVersion to, ObjectNode out) {
            template.render(source).ifPresent(text -> put(out, target, text, from, to));
        }

        @Override
        public String describe() {
            return target + " aus " + template.text();
        }
    }

    /**
     * Setzt ein Feld auf das Ergebnis eines Ausdrucks. Anders als bei den festen Schritten muss der Typ genau passen:
     * ein falsches Ergebnis ist hier ein Fehler im Ausdruck und kein Wert, den es in der Zielversion nicht gibt.
     */
    public record Compute(String target, Expression expression) implements Step {

        @Override
        public Set<String> sources() {
            return Set.of();
        }

        @Override
        public Set<String> targets() {
            return Set.of(target);
        }

        @Override
        public void run(ObjectNode source, SchemaVersion from, SchemaVersion to, ObjectNode out) {
            FieldDeclaration field = to.field(target).orElseThrow();
            String at = "v" + from.number() + "→v" + to.number() + ", Ausdruck " + expression.source() + ": ";
            JsonNode value;
            try {
                Object result = expression.evaluate(
                        Json.MAPPER.convertValue(source, new TypeReference<Map<String, Object>>() { }), names(from));
                value = toJson(result, field.type());
            } catch (Expression.EvaluationException | IllegalArgumentException e) {
                throw new MigrationException(target, at + e.getMessage());
            }
            if (value == null) {
                return;
            }
            List<FieldDeclaration> fields = List.of(field);
            List<Violation> wrong = Validator.validateView(
                    Normalizer.normalize(Json.object().set(target, value), fields), fields);
            if (!wrong.isEmpty()) {
                throw new MigrationException(target, at + "Ergebnis " + Json.render(value) + " passt nicht: " + wrong);
            }
            out.set(target, value);
        }

        @Override
        public String describe() {
            return target + " = " + expression.source();
        }

        static Set<String> names(SchemaVersion version) {
            return version.fields().stream().map(FieldDeclaration::name).collect(Collectors.toSet());
        }

        /** @param type erwarteter Typ oder {@code null}, wenn an dieser Stelle keiner deklariert ist */
        private static JsonNode toJson(Object value, FieldType type) {
            if (value == null || value == Jsonata.NULL_VALUE) {
                return null;
            }
            if (type instanceof ArrayType || value instanceof List) {
                // JSONata macht aus einer Folge mit einem Element das Element selbst
                List<?> elements = value instanceof List<?> l ? l : List.of(value);
                FieldType element = type instanceof ArrayType a ? a.element() : null;
                ArrayNode out = Json.array();
                for (Object e : elements) {
                    out.add(toJson(e, element));
                }
                return out;
            }
            if (value instanceof Map<?, ?> map) {
                ObjectNode out = Json.object();
                map.forEach((key, v) -> {
                    FieldType nested = type instanceof ObjectType o ? o.fields().stream()
                            .filter(f -> f.name().equals(key)).map(FieldDeclaration::type).findFirst().orElse(null) : null;
                    JsonNode node = toJson(v, nested);
                    if (node != null) {
                        out.set(String.valueOf(key), node);
                    }
                });
                return out;
            }
            if (value instanceof Number n) {
                // gerechnet wird mit Kommazahlen: 3000.0 ist trotzdem eine Ganzzahl
                BigDecimal number = new BigDecimal(n.toString());
                boolean isInt = number.stripTrailingZeros().scale() <= 0
                        && number.abs().compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) <= 0;
                return isInt ? IntNode.valueOf(number.intValue()) : DecimalNode.valueOf(number);
            }
            if (value instanceof String s) {
                return TextNode.valueOf(s);
            }
            if (value instanceof Boolean b) {
                return BooleanNode.valueOf(b);
            }
            throw new IllegalArgumentException("Ergebnis ist kein JSON-Wert");
        }
    }

    /** Zerlegt den ganzen Wert eines Felds: jede benannte Gruppe füllt das gleichnamige Feld. */
    public record Split(String source, String pattern) implements Step {

        /** @throws IllegalArgumentException wenn das Muster ungültig ist oder keine benannte Gruppe hat */
        public Split {
            if (Pattern.compile(pattern).namedGroups().isEmpty()) {
                throw new IllegalArgumentException("braucht mindestens eine benannte Gruppe (?<feld>…)");
            }
        }

        @Override
        public Set<String> sources() {
            return Set.of(source);
        }

        @Override
        public Set<String> targets() {
            return Set.copyOf(Pattern.compile(pattern).namedGroups().keySet());
        }

        @Override
        public void run(ObjectNode doc, SchemaVersion from, SchemaVersion to, ObjectNode out) {
            JsonNode value = doc.get(source);
            if (isAbsent(value)) {
                return;
            }
            Matcher m = Pattern.compile(pattern).matcher(value.asText());
            if (!m.matches()) {
                return;
            }
            for (String target : targets()) {
                String text = m.group(target);
                if (text != null) {
                    put(out, target, text, from, to);
                }
            }
        }

        @Override
        public String describe() {
            return source + " zerlegt mit " + pattern;
        }
    }

    /** Rechnet eine Ganzzahl um: {@code source * factor / divisor}, kaufmännisch gerundet. */
    public record Scale(String source, String target, int factor, int divisor) implements Step {

        public Scale {
            if (factor < 1 || divisor < 1) {
                throw new IllegalArgumentException("factor und divisor müssen mindestens 1 sein");
            }
        }

        public boolean mayRound() {
            return factor % divisor != 0;
        }

        @Override
        public Set<String> sources() {
            return Set.of(source);
        }

        @Override
        public Set<String> targets() {
            return Set.of(target);
        }

        @Override
        public void run(ObjectNode doc, SchemaVersion from, SchemaVersion to, ObjectNode out) {
            JsonNode value = doc.get(source);
            if (isAbsent(value) || !value.isIntegralNumber()) {
                return;
            }
            BigDecimal scaled = value.decimalValue().multiply(BigDecimal.valueOf(factor))
                    .divide(BigDecimal.valueOf(divisor), 0, RoundingMode.HALF_UP);
            put(out, target, scaled.toPlainString(), from, to); // zu groß für int: bleibt leer
        }

        @Override
        public String describe() {
            return target + " = " + source + (factor == 1 ? "" : " × " + factor) + (divisor == 1 ? "" : " ÷ " + divisor);
        }
    }

    static ObjectNode run(List<Step> steps, ObjectNode source, SchemaVersion from, SchemaVersion to) {
        ObjectNode out = Json.object();
        steps.forEach(step -> step.run(source, from, to, out));
        return out;
    }

    static Set<String> targets(List<Step> steps) {
        return steps.stream().flatMap(s -> s.targets().stream()).collect(Collectors.toCollection(TreeSet::new));
    }

    private static void put(ObjectNode out, String target, String text, SchemaVersion from, SchemaVersion to) {
        FieldDeclaration field = to.field(target).orElse(null);
        if (field == null) {
            return;
        }
        // Nach unten heißt ein fehlender Enum-Wert: die ältere Version kennt ihn nicht.
        boolean unknown = field.type() instanceof EnumType e && !e.values().contains(text)
                && (to.number() < from.number() || text.equals(EnumType.UNKNOWN));
        fromText(unknown ? EnumType.UNKNOWN : text, field.type()).ifPresent(value -> out.set(target, value));
    }

    private static Optional<JsonNode> fromText(String text, FieldType type) {
        return switch (type) {
            case StringType s -> Optional.of(TextNode.valueOf(text));
            case EnumType e -> e.values().contains(text) || text.equals(EnumType.UNKNOWN) ? Optional.of(TextNode.valueOf(text)) : Optional.empty();
            case IntType i -> {
                try {
                    yield Optional.of(IntNode.valueOf(Integer.parseInt(text)));
                } catch (NumberFormatException notAnInt) {
                    yield Optional.empty();
                }
            }
            case ObjectType o -> throw new IllegalStateException("von SchemaChecks ausgeschlossen");
            case ArrayType a -> throw new IllegalStateException("von SchemaChecks ausgeschlossen");
        };
    }

    private static boolean isAbsent(JsonNode value) {
        return value == null || value.isNull();
    }
}

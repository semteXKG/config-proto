package com.example.configproto.schema;

import com.example.configproto.engine.DownSpec.DownKind;
import com.example.configproto.engine.Expression;
import com.example.configproto.engine.FieldDeclaration;
import com.example.configproto.engine.FieldType;
import com.example.configproto.engine.Json;
import com.example.configproto.engine.MigrationSteps;
import com.example.configproto.engine.MigrationSteps.Assign;
import com.example.configproto.engine.MigrationSteps.Compute;
import com.example.configproto.engine.MigrationSteps.Scale;
import com.example.configproto.engine.MigrationSteps.Split;
import com.example.configproto.engine.MigrationSteps.Step;
import com.example.configproto.engine.RetirePlan;
import com.example.configproto.engine.SchemaDefinitionException;
import com.example.configproto.engine.SchemaVersion;
import com.example.configproto.engine.Template;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Schema-Versionen als JSON. Jede nennt mit {@code id} ihr Schema und mit {@code version} ihre Nummer, sonst nur, was
 * sich gegenüber der vorigen ändert:
 *
 * <ul>
 *   <li>{@code fields} mit neuem Namen: neues Feld. Ersetzt es andere ({@code replaces}), entfallen diese.</li>
 *   <li>{@code fields} mit bekanntem Namen: Änderung; nicht genannte Eigenschaften bleiben, {@code null} entfernt
 *       eine. Enum-Mappings gehören zum jeweiligen Schritt und werden nicht übernommen.</li>
 *   <li>{@code removes}: Felder, die ersatzlos entfallen.</li>
 *   <li>{@code migration}: Umrechnungen, die sich nicht aus einem Feld ergeben, siehe {@link MigrationSteps}.</li>
 *   <li>{@code supportedFrom}: schaltet alle Versionen vor der genannten ab.</li>
 *   <li>{@code retire}: geplantes Ende älterer Versionen, siehe {@link RetirePlan}.</li>
 *   <li>Alles andere bleibt, wie es war. Ein vergessenes Feld kann so nicht still verschwinden.</li>
 * </ul>
 *
 * <p>Geprüft wird hier nur das Format; unbekannte Eigenschaften sind Fehler. Ob das Schema in sich stimmt, prüft die
 * {@link com.example.configproto.engine.SchemaRegistry}.
 */
public final class SchemaJson {

    private static final ObjectMapper STRICT = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]*");
    /** Die ID ist zugleich Ordnername und Schlüssel unter {@code config.schemas}, daher keine Großbuchstaben. */
    private static final Pattern SCHEMA_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final Set<String> VERSION_KEYS = Set.of("id", "version", "major", "fields", "removes",
            "migration", "supportedFrom", "retire");
    private static final Set<String> RETIRE_KEYS = Set.of("olderThan", "deprecatedFrom", "readOnlyFrom", "goneFrom");
    private static final Set<String> NESTED_KEYS = Set.of("name", "type", "required", "default");
    private static final Set<String> FIELD_KEYS = Set.of("name", "type", "required", "default", "derived",
            "materializeDefault", "replaces", "down", "downPattern", "downRule", "creatableFromOlder",
            "enumDownMapping", "enumUpMapping", "enumOverwritableFromOlder");
    private static final Set<String> STEP_KEYS = Set.of("enumDownMapping", "enumUpMapping");
    /** Wirken nur in dem Schritt, in dem das Feld dazukommt; bei einer Änderung blieben sie folgenlos. */
    private static final Set<String> NEW_FIELD_KEYS = Set.of("replaces", "derived", "downPattern");

    /** Feld mit seinem vollständigen JSON (inklusive Übernommenem) und der daraus gelesenen Deklaration. */
    private record Declared(String name, ObjectNode json, int since, FieldDeclaration declaration) {
    }

    private final List<String> errors = new ArrayList<>();

    private SchemaJson() {
    }

    /** Liest eine Definition als JSON-Objekt. Doppelte Schlüssel sind ein Fehler. */
    public static ObjectNode parse(byte[] json) {
        try {
            if (STRICT.readTree(json) instanceof ObjectNode object) {
                return object;
            }
            throw new SchemaDefinitionException(List.of("JSON-Objekt erwartet"));
        } catch (JsonProcessingException e) {
            String line = e.getLocation() == null ? "" : " (Zeile " + e.getLocation().getLineNr() + ")";
            throw new SchemaDefinitionException(List.of("Ungültiges JSON: " + e.getOriginalMessage() + line));
        } catch (IOException e) {
            throw new SchemaDefinitionException(List.of("Ungültiges JSON: " + e.getMessage()));
        }
    }

    /** ID des Schemas, zu dem eine Definition gehört. */
    public static String idOf(ObjectNode definition) {
        JsonNode id = definition.get("id");
        if (id == null || !id.isTextual() || !SCHEMA_ID.matcher(id.textValue()).matches()) {
            throw new SchemaDefinitionException(List.of("id fehlt oder ist ungültig. Erlaubt sind Kleinbuchstaben, "
                    + "Ziffern und Bindestriche, z.B. \"sensor\""));
        }
        return id.textValue();
    }

    /** Versionsnummer einer Definition. */
    public static int versionOf(ObjectNode definition) {
        JsonNode version = definition.get("version");
        if (version == null || !version.isInt() || version.asInt() < 1) {
            throw new SchemaDefinitionException(List.of("version muss eine Ganzzahl ab 1 sein"));
        }
        return version.asInt();
    }

    /**
     * Alle Versionen eines Schemas mit ihren vollständigen Feldlisten, aufsteigend.
     *
     * @throws SchemaDefinitionException mit allen Formatfehlern auf einmal
     */
    public static List<SchemaVersion> toVersions(Collection<ObjectNode> definitions) {
        List<ObjectNode> sorted = definitions.stream().sorted(Comparator.comparingInt(SchemaJson::versionOf)).toList();
        SchemaJson reader = new SchemaJson();
        List<SchemaVersion> versions = new ArrayList<>();
        List<Declared> fields = List.of();
        int expected = -1;
        for (ObjectNode definition : sorted) {
            int version = versionOf(definition);
            if (expected > 0 && version != expected) {
                // Jede Version baut auf der vorigen auf, Weiterlesen brächte nur Folgefehler.
                reader.errors.add(version < expected ? "Version v" + version + " ist doppelt definiert"
                        : "Versionen sind nicht lückenlos: v" + expected + " fehlt");
                break;
            }
            expected = version + 1;
            fields = reader.next(fields, definition, version);
            versions.add(new SchemaVersion(version, reader.bool(definition, "major", false, "v" + version),
                    fields.stream().map(Declared::declaration).toList(),
                    reader.migration(definition, "v" + version + ".migration"),
                    reader.integer(definition, "supportedFrom", "v" + version),
                    reader.retire(definition, "v" + version + ".retire")));
        }
        if (!reader.errors.isEmpty()) {
            throw new SchemaDefinitionException(reader.errors);
        }
        return versions;
    }

    /**
     * Bereitet eine Definition vor, die gerade hochgeladen wird. Fehlt bei {@code retire} der Beginn der Ankündigung,
     * gilt der jetzige Zeitpunkt. In der Datei muss er stehen, weil nach einem Neustart niemand mehr wüsste, wann die
     * Version online ging.
     *
     * @throws SchemaDefinitionException wenn ein Ende schon vorbei ist; in einer Datei, die beim Start geladen wird, ist
     *                                   das dagegen normal
     */
    public static ObjectNode forUpload(ObjectNode definition, Instant now) {
        ObjectNode result = definition.deepCopy();
        if (!(result.get("retire") instanceof ObjectNode retire)) {
            return result;
        }
        SchemaJson reader = new SchemaJson(); // Formatfehler meldet später toVersions
        List<String> overdue = new ArrayList<>();
        for (String key : List.of("readOnlyFrom", "goneFrom")) {
            Instant end = reader.instant(retire, key, "retire");
            if (end != null && !end.isAfter(now)) {
                overdue.add("v" + versionOf(definition) + ".retire." + key + ": " + end
                        + " ist schon vorbei. Sofort abschalten geht mit supportedFrom");
            }
        }
        if (!overdue.isEmpty()) {
            throw new SchemaDefinitionException(overdue);
        }
        if (!retire.has("deprecatedFrom")) {
            retire.put("deprecatedFrom", now.truncatedTo(ChronoUnit.SECONDS).toString());
        }
        return result;
    }

    private RetirePlan retire(ObjectNode definition, String at) {
        JsonNode json = definition.get("retire");
        if (json == null) {
            return null;
        }
        if (!json.isObject()) {
            errors.add(at + ": Objekt mit olderThan und Zeitpunkten erwartet");
            return null;
        }
        checkKeys(json, RETIRE_KEYS, at);
        int before = errors.size();
        Integer olderThan = integer(json, "olderThan", at);
        if (olderThan == null && errors.size() == before) {
            errors.add(at + ".olderThan fehlt: betroffen sind alle Versionen vor der genannten");
        }
        Instant deprecatedFrom = instant(json, "deprecatedFrom", at);
        if (!json.has("deprecatedFrom")) {
            errors.add(at + ".deprecatedFrom fehlt. Nur bei POST /schemas trägt der Server den Zeitpunkt selbst ein");
        }
        RetirePlan plan = olderThan == null ? null : new RetirePlan(olderThan, deprecatedFrom,
                instant(json, "readOnlyFrom", at), instant(json, "goneFrom", at));
        return errors.size() == before ? plan : null;
    }

    private Instant instant(JsonNode node, String key, String at) {
        JsonNode value = node.get(key);
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value.asText());
        } catch (DateTimeParseException e) {
            errors.add(at + "." + key + ": Zeitpunkt wie \"2027-05-01T00:00:00Z\" erwartet, war " + value);
            return null;
        }
    }

    private List<Declared> next(List<Declared> previous, ObjectNode definition, int version) {
        String at = "v" + version;
        checkKeys(definition, VERSION_KEYS, at);
        List<Declared> fields = new ArrayList<>(previous);
        Set<String> gone = new HashSet<>();
        Set<String> seen = new HashSet<>();

        int i = -1;
        for (JsonNode entry : array(definition, "fields", at)) {
            i++;
            String name = name(entry, at + ".fields[" + i + "]");
            if (name == null) {
                continue;
            }
            String id = at + "." + name;
            if (!seen.add(name)) {
                errors.add(id + ": doppelt definiert");
                continue;
            }
            checkKeys(entry, FIELD_KEYS, id);
            int existing = indexOf(fields, name);
            if (existing >= 0) {
                Declared old = fields.get(existing);
                for (String key : NEW_FIELD_KEYS) {
                    if (entry.has(key)) {
                        errors.add(id + ": " + key + " geht nur für neue Felder, " + name + " gibt es seit v"
                                + old.since());
                    }
                }
                ObjectNode merged = old.json().deepCopy();
                merged.remove(STEP_KEYS);
                merged.setAll((ObjectNode) entry);
                fields.set(existing, declare(name, merged, old.since(), id));
            } else {
                Declared added = declare(name, ((ObjectNode) entry).deepCopy(), version, id);
                // Ein Ersatz steht an der Stelle des ersten ersetzten Feldes, damit die Reihenfolge lesbar bleibt.
                int position = added.declaration().replaces().stream()
                        .mapToInt(r -> indexOf(fields, r)).filter(p -> p >= 0).min().orElse(fields.size());
                fields.add(position, added);
                gone.addAll(added.declaration().replaces());
            }
        }
        for (String name : strings(definition, "removes", at)) {
            if (indexOf(previous, name) < 0) {
                errors.add(at + ": removes nennt '" + name + "', das es in der vorigen Version nicht gibt");
            } else if (seen.contains(name)) {
                errors.add(at + "." + name + ": steht gleichzeitig in fields und removes");
            }
            gone.add(name);
        }
        fields.removeIf(f -> gone.contains(f.name()));
        return fields;
    }

    private Declared declare(String name, ObjectNode json, int since, String at) {
        List<String> nulls = new ArrayList<>();
        json.properties().forEach(e -> {
            if (e.getValue().isNull()) {
                nulls.add(e.getKey());
            }
        });
        json.remove(nulls);
        return new Declared(name, json, since, field(name, json, since, at));
    }

    private FieldDeclaration field(String name, ObjectNode json, int since, String at) {
        FieldType type = type(json.get("type"), since, at);
        FieldDeclaration.Builder builder = FieldDeclaration.field(name, type).since(since)
                .materializeDefault(bool(json, "materializeDefault", false, at))
                .creatableFromOlder(bool(json, "creatableFromOlder", true, at))
                .enumOverwritableFromOlder(bool(json, "enumOverwritableFromOlder", true, at))
                .replaces(strings(json, "replaces", at).toArray(String[]::new));
        if (bool(json, "required", false, at)) {
            builder.required();
        }

        String derived = text(json, "derived", null, at);
        if (json.has("default")) {
            builder.defaultStatic(json.get("default"));
            if (derived != null) {
                errors.add(at + ": default und derived schließen sich aus");
            }
        } else if (derived != null) {
            try {
                builder.defaultDerived(Template.parse(derived));
            } catch (IllegalArgumentException e) {
                errors.add(at + ".derived: " + e.getMessage());
            }
        }

        DownKind kind = downKind(text(json, "down", "drop", at), at);
        String pattern = text(json, "downPattern", null, at);
        String rule = text(json, "downRule", kind == DownKind.DROP ? "entfernen" : "", at);
        try {
            builder.down(kind, rule, pattern);
        } catch (IllegalArgumentException e) {
            errors.add(at + ".downPattern: " + e.getMessage());
        }

        for (String key : STEP_KEYS) {
            if (json.has(key) && !(type instanceof FieldType.EnumType)) {
                errors.add(at + ": " + key + " gilt nur für Enum-Felder");
            }
        }
        return builder.enumDownMapping(mapping(json, "enumDownMapping", at))
                .enumUpMapping(mapping(json, "enumUpMapping", at))
                .build();
    }

    /** Bei Fehlern STRING als Platzhalter, damit auch der Rest geprüft wird; die Definition ist dann ohnehin ungültig. */
    private FieldType type(JsonNode node, int since, String at) {
        if (node == null) {
            errors.add(at + ": type fehlt");
            return FieldType.STRING;
        }
        if (node.isTextual() && node.asText().equals("string")) {
            return FieldType.STRING;
        }
        if (node.isTextual() && node.asText().equals("int")) {
            return FieldType.INT;
        }
        if (node.isObject() && node.size() == 1) {
            if (node.has("enum")) {
                return FieldType.enumOf(strings(node, "enum", at).toArray(String[]::new));
            }
            if (node.has("array")) {
                return FieldType.arrayOf(type(node.get("array"), since, at + "[]"));
            }
            if (node.has("object")) {
                return objectType(node, since, at);
            }
        }
        errors.add(at + ": unbekannter Typ " + node
                + ", erlaubt sind \"string\", \"int\", {\"enum\": […]}, {\"object\": […]} und {\"array\": …}");
        return FieldType.STRING;
    }

    private FieldType objectType(JsonNode node, int since, String at) {
        Map<String, FieldDeclaration> fields = new LinkedHashMap<>();
        int i = -1;
        for (JsonNode entry : array(node, "object", at)) {
            i++;
            String name = name(entry, at + "[" + i + "]");
            if (name == null) {
                continue;
            }
            checkKeys(entry, NESTED_KEYS, at + "." + name);
            FieldDeclaration field = declare(name, ((ObjectNode) entry).deepCopy(), since, at + "." + name).declaration();
            if (fields.put(name, field) != null) {
                errors.add(at + "." + name + ": doppelt definiert");
            }
        }
        return FieldType.object(fields.values().toArray(FieldDeclaration[]::new));
    }

    private MigrationSteps migration(ObjectNode definition, String at) {
        JsonNode migration = definition.get("migration");
        if (migration == null) {
            return MigrationSteps.NONE;
        }
        if (!migration.isObject()) {
            errors.add(at + ": Objekt mit up und down erwartet");
            return MigrationSteps.NONE;
        }
        checkKeys(migration, Set.of("up", "down"), at);
        return new MigrationSteps(steps(migration, "up", at), steps(migration, "down", at));
    }

    private List<Step> steps(JsonNode migration, String direction, String at) {
        List<Step> out = new ArrayList<>();
        int i = -1;
        for (JsonNode entry : array(migration, direction, at)) {
            i++;
            String id = at + "." + direction + "[" + i + "]";
            try {
                Step step = step(entry, id);
                if (step != null) {
                    out.add(step);
                }
            } catch (IllegalArgumentException e) {
                String key = entry.has("expr") ? ".expr" : entry.has("set") ? ".template" : entry.has("split") ? ".pattern" : "";
                errors.add(id + key + ": " + e.getMessage());
            }
        }
        return out;
    }

    /** {@code null}, wenn der Schritt so fehlerhaft ist, dass er sich nicht bauen lässt. */
    private Step step(JsonNode entry, String at) {
        if (entry.has("set")) {
            checkKeys(entry, Set.of("set", "template", "expr"), at);
            String target = requiredText(entry, "set", at);
            if (entry.has("expr")) {
                if (entry.has("template")) {
                    errors.add(at + ": entweder template oder expr, nicht beides");
                }
                String expr = requiredText(entry, "expr", at);
                return target == null || expr == null ? null : new Compute(target, new Expression(expr));
            }
            String template = requiredText(entry, "template", at);
            return target == null || template == null ? null : new Assign(target, Template.parse(template));
        }
        if (entry.has("split")) {
            checkKeys(entry, Set.of("split", "pattern"), at);
            String source = requiredText(entry, "split", at);
            String pattern = requiredText(entry, "pattern", at);
            return source == null || pattern == null ? null : new Split(source, pattern);
        }
        if (entry.has("scale")) {
            checkKeys(entry, Set.of("scale", "to", "factor", "divisor"), at);
            String source = requiredText(entry, "scale", at);
            String target = requiredText(entry, "to", at);
            if (!entry.has("factor") && !entry.has("divisor")) {
                errors.add(at + ": scale braucht factor oder divisor");
                return null;
            }
            for (String key : List.of("factor", "divisor")) {
                if (entry.has(key) && !entry.get(key).isInt()) {
                    errors.add(at + ": " + key + " muss eine Ganzzahl sein");
                    return null;
                }
            }
            return source == null || target == null ? null
                    : new Scale(source, target, entry.path("factor").asInt(1), entry.path("divisor").asInt(1));
        }
        errors.add(at + ": unbekannter Schritt " + entry + ", erlaubt sind set, split und scale");
        return null;
    }

    private String requiredText(JsonNode node, String key, String at) {
        if (!node.has(key)) {
            errors.add(at + ": " + key + " fehlt");
        }
        return text(node, key, null, at);
    }

    private String name(JsonNode entry, String at) {
        if (!entry.isObject()) {
            errors.add(at + ": Objekt erwartet");
            return null;
        }
        String name = text(entry, "name", null, at);
        if (name == null) {
            if (!entry.has("name")) {
                errors.add(at + ": name fehlt");
            }
            return null;
        }
        if (!FIELD_NAME.matcher(name).matches()) {
            errors.add(at + ": name '" + name + "' darf nur Buchstaben, Ziffern, _ und - enthalten");
            return null;
        }
        return name;
    }

    private DownKind downKind(String text, String at) {
        return switch (text) {
            case "drop" -> DownKind.DROP;
            case "map" -> DownKind.MAP;
            case "lossy" -> DownKind.LOSSY;
            default -> {
                errors.add(at + ": down '" + text + "' gibt es nicht, erlaubt sind drop, map und lossy");
                yield DownKind.DROP;
            }
        };
    }

    private void checkKeys(JsonNode node, Set<String> allowed, String at) {
        node.fieldNames().forEachRemaining(key -> {
            if (!allowed.contains(key)) {
                errors.add(at + ": unbekannte Eigenschaft '" + key + "', erlaubt sind " + new TreeSet<>(allowed));
            }
        });
    }

    private boolean bool(JsonNode node, String key, boolean fallback, String at) {
        JsonNode value = node.get(key);
        if (value == null) {
            return fallback;
        }
        if (!value.isBoolean()) {
            errors.add(at + ": " + key + " muss true oder false sein");
        }
        return value.asBoolean(fallback);
    }

    /** {@code null}, wenn nicht angegeben. */
    private Integer integer(JsonNode node, String key, String at) {
        JsonNode value = node.get(key);
        if (value == null) {
            return null;
        }
        if (!value.isInt()) {
            errors.add(at + ": " + key + " muss eine Ganzzahl sein");
            return null;
        }
        return value.asInt();
    }

    private String text(JsonNode node, String key, String fallback, String at) {
        JsonNode value = node.get(key);
        if (value == null) {
            return fallback;
        }
        if (!value.isTextual()) {
            errors.add(at + ": " + key + " muss ein Text sein");
            return fallback;
        }
        return value.asText();
    }

    private JsonNode array(JsonNode node, String key, String at) {
        JsonNode value = node.get(key);
        if (value == null) {
            return Json.array();
        }
        if (!value.isArray()) {
            errors.add(at + ": " + key + " muss eine Liste sein");
            return Json.array();
        }
        return value;
    }

    private List<String> strings(JsonNode node, String key, String at) {
        List<String> out = new ArrayList<>();
        for (JsonNode value : array(node, key, at)) {
            if (value.isTextual()) {
                out.add(value.asText());
            } else {
                errors.add(at + ": " + key + " darf nur Texte enthalten");
            }
        }
        return out;
    }

    private Map<String, String> mapping(JsonNode node, String key, String at) {
        Map<String, String> out = new LinkedHashMap<>();
        JsonNode value = node.get(key);
        if (value == null) {
            return out;
        }
        if (!value.isObject()) {
            errors.add(at + ": " + key + " muss ein Objekt sein");
            return out;
        }
        value.properties().forEach(e -> {
            if (e.getValue().isTextual()) {
                out.put(e.getKey(), e.getValue().asText());
            } else {
                errors.add(at + ": " + key + "." + e.getKey() + " muss ein Text sein");
            }
        });
        return out;
    }

    private static int indexOf(List<Declared> fields, String name) {
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).name().equals(name)) {
                return i;
            }
        }
        return -1;
    }
}

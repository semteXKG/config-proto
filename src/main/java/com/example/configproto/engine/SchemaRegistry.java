package com.example.configproto.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Alle Schema-Versionen und die Schritte dazwischen. Prüft die Deklarationen beim Erzeugen (Startfehler).
 *
 * <p>Einfache Schritte leitet {@link DeclaredMigration} aus den Deklarationen ab. Eine {@link Migration} muss nur
 * registriert werden, wo ein Feld echte Logik braucht, und nur für diese Felder.
 */
public final class SchemaRegistry {

    private final NavigableMap<Integer, SchemaVersion> versions = new TreeMap<>();
    /** Schritt v→v+1 unter dem Schlüssel v. */
    private final Map<Integer, Migration> steps = new HashMap<>();

    public SchemaRegistry(List<SchemaVersion> versions, List<Migration> migrations) {
        List<String> errors = new ArrayList<>();
        for (SchemaVersion v : versions) {
            if (this.versions.put(v.number(), v) != null) {
                errors.add("Version v" + v.number() + " doppelt registriert");
            }
        }
        Map<Integer, Migration> own = new HashMap<>();
        for (Migration m : migrations) {
            if (own.put(m.fromVersion(), m) != null) {
                errors.add("Migration ab v" + m.fromVersion() + " doppelt registriert");
            }
        }
        errors.addAll(SchemaChecks.check(this.versions, own));
        if (!errors.isEmpty()) {
            throw new SchemaDefinitionException(errors);
        }
        for (int v = oldestVersion(); v < latestVersion(); v++) {
            steps.put(v, new DeclaredMigration(this.versions.get(v), this.versions.get(v + 1), own.get(v)));
        }
    }

    public int latestVersion() {
        return versions.lastKey();
    }

    public int oldestVersion() {
        return versions.firstKey();
    }

    /** Älteste Version, deren Clients noch bedient werden; alle davor sind durch {@code supportedFrom} abgeschaltet. */
    public int supportedFrom() {
        return versions.values().stream().map(SchemaVersion::supportedFrom).filter(Objects::nonNull)
                .mapToInt(Integer::intValue).max().orElse(oldestVersion());
    }

    public List<SchemaVersion> versions() {
        return List.copyOf(versions.values());
    }

    public SchemaVersion version(int k) {
        SchemaVersion v = versions.get(k);
        if (v == null) {
            throw new UnknownVersionException(k, k > latestVersion());
        }
        return v;
    }

    public SchemaVersion latest() {
        return versions.lastEntry().getValue();
    }

    /** {@code down(doc, K)}: Dokument der neuesten Version in Version K übersetzen. */
    public ObjectNode toVersion(JsonNode latestDoc, int k) {
        version(k);
        ObjectNode doc = asObject(latestDoc).deepCopy();
        for (int v = latestVersion(); v > k; v--) {
            doc = steps.get(v - 1).down(doc);
        }
        return doc;
    }

    /** {@code up(doc, K→N)}: Dokument der Version K in die neueste Version übersetzen. */
    public ObjectNode toLatest(JsonNode doc, int k) {
        version(k);
        ObjectNode result = asObject(doc).deepCopy();
        for (int v = k; v < latestVersion(); v++) {
            result = steps.get(v).up(result);
        }
        return result;
    }

    /**
     * Felder der neuesten Version, für die {@code up(down(x, K), K)} den Wert exakt wiederherstellt: sichtbar
     * in vK oder verlustfrei (map) auf vK-Felder abgebildet. Ausgenommen sind hidden (drop) und lossy Felder
     * sowie Enums, deren down-Mapping nicht umkehrbar ist.
     */
    public Set<String> roundTripStableFields(int k) {
        version(k);
        Set<String> stable = new LinkedHashSet<>();
        for (FieldDeclaration f : latest().fields()) {
            if (isStable(f.name(), latestVersion(), k)) {
                stable.add(f.name());
            }
        }
        return stable;
    }

    /** Ob das Feld beim Schritt in diese Version eigenen Code braucht, statt aus der Deklaration abgeleitet zu sein. */
    public boolean needsOwnMigration(String field, int version) {
        SchemaVersion before = versions.get(version - 1);
        SchemaVersion current = version(version);
        return before != null && current.field(field)
                .filter(f -> !DeclaredMigration.hasSteps(f, before, current))
                .flatMap(f -> DeclaredMigration.reasonForOwnCode(f, before)).isPresent();
    }

    /** Beschreibung der {@link MigrationSteps}, die das Feld beim Schritt in diese Version umrechnen. */
    public MigrationSteps stepsFor(String field, int version) {
        SchemaVersion before = versions.get(version - 1);
        SchemaVersion current = version(version);
        if (before == null || !current.has(field)) {
            return MigrationSteps.NONE;
        }
        List<String> old = DeclaredMigration.predecessors(current.field(field).orElseThrow(), before);
        return new MigrationSteps(
                current.migration().up().stream().filter(s -> s.targets().contains(field)).toList(),
                current.migration().down().stream().filter(s -> !Collections.disjoint(s.targets(), old)).toList());
    }

    /** Enum-Werte, die in dieser Version dazukamen und für die vorige {@link FieldType.EnumType#UNKNOWN} sind. */
    public List<String> unknownToOlder(String field, int version) {
        SchemaVersion before = versions.get(version - 1);
        SchemaVersion current = version(version);
        return before == null ? List.of() : current.field(field)
                .filter(f -> !DeclaredMigration.hasSteps(f, before, current))
                .flatMap(f -> DeclaredMigration.enumMapping(f, before))
                .map(EnumMapping::unknownToOlder).orElse(List.of());
    }

    private boolean isStable(String name, int inVersion, int k) {
        if (inVersion <= k) {
            return true;
        }
        FieldDeclaration f = versions.get(inVersion).field(name).orElseThrow();
        return DeclaredMigration.losslessCarriers(f, versions.get(inVersion - 1), versions.get(inVersion))
                .map(carriers -> carriers.stream().allMatch(c -> isStable(c, inVersion - 1, k)))
                .orElse(false);
    }

    /** Ob ein alter Client einen Wert ersetzen darf, den seine Version nicht verlustfrei darstellt. */
    enum Overwrite {
        /** Enum-Feld: der Client ersetzt den ganzen Wert bewusst, sonst geht nichts verloren. */
        ALLOWED,
        /** Enum-Feld, aber im Schema mit {@code enumOverwritableFromOlder: false} abgeschaltet. */
        FORBIDDEN_BY_SCHEMA,
        /** Kein Enum-Feld: der Wert enthält womöglich Teile, die der Client nie gesehen hat (z.B. {@code url}). */
        WOULD_LOSE_HIDDEN_PARTS
    }

    /**
     * Entscheidet für ein Feld der neuesten Version, ob ein vK-Client einen für ihn nicht darstellbaren Wert
     * ersetzen darf. Voraussetzung ist, dass zwischen vK und vN nur Enum-Mappings und Umbenennungen liegen.
     */
    Overwrite overwriteFrom(DocPath latestPath, int k) {
        if (latestPath.segments().size() != 1 || latestPath.topLevelField() == null) {
            return Overwrite.WOULD_LOSE_HIDDEN_PARTS;
        }
        FieldDeclaration newest = latest().field(latestPath.topLevelField()).orElse(null);
        FieldDeclaration f = newest;
        for (int v = latestVersion(); v > k; v--) {
            if (f == null || !(f.type() instanceof FieldType.EnumType)) {
                return Overwrite.WOULD_LOSE_HIDDEN_PARTS;
            }
            SchemaVersion before = versions.get(v - 1);
            if (DeclaredMigration.hasSteps(f, before, versions.get(v))
                    || DeclaredMigration.reasonForOwnCode(f, before).isPresent()) {
                return Overwrite.WOULD_LOSE_HIDDEN_PARTS;
            }
            String oldName = before.has(f.name()) || f.replaces().isEmpty() ? f.name() : f.replaces().get(0);
            f = before.field(oldName).orElse(null);
        }
        if (f == null) {
            return Overwrite.WOULD_LOSE_HIDDEN_PARTS;
        }
        return newest.enumOverwritableFromOlder() ? Overwrite.ALLOWED : Overwrite.FORBIDDEN_BY_SCHEMA;
    }

    /**
     * Bildet einen Pfad der neuesten Version auf die Pfade ab, unter denen ein vK-Client das Feld sieht
     * (z.B. {@code url} → {@code host}, {@code port} für v1). Unsichtbare Felder werden markiert.
     */
    public List<String> clientPaths(DocPath latestPath, int k) {
        String top = latestPath.topLevelField();
        if (top == null || k == latestVersion()) {
            return List.of(latestPath.toString());
        }
        return resolve(top, latestVersion(), k).stream()
                .map(name -> name.equals(top) ? latestPath.toString() : name)
                .toList();
    }

    private List<String> resolve(String name, int inVersion, int k) {
        Optional<FieldDeclaration> f = version(inVersion).field(name);
        if (f.isEmpty() || f.get().since() <= k) {
            return List.of(name);
        }
        if (f.get().replaces().isEmpty()) {
            return List.of(name + " (in v" + k + " nicht sichtbar)");
        }
        return f.get().replaces().stream()
                .flatMap(r -> resolve(r, f.get().since() - 1, k).stream())
                .toList();
    }

    private static ObjectNode asObject(JsonNode doc) {
        if (doc == null || !doc.isObject()) {
            throw new IllegalArgumentException("Dokument muss ein JSON-Objekt sein");
        }
        return (ObjectNode) doc;
    }
}

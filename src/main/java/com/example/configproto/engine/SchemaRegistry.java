package com.example.configproto.engine;

import com.example.configproto.engine.DownSpec.DownKind;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/** Alle Schema-Versionen und Migrationen. Prüft die Deklarationen beim Erzeugen (Startfehler). */
public final class SchemaRegistry {

    private final NavigableMap<Integer, SchemaVersion> versions = new TreeMap<>();
    private final Map<Integer, Migration> migrations = new HashMap<>();

    public SchemaRegistry(List<SchemaVersion> versions, List<Migration> migrations) {
        List<String> errors = new ArrayList<>();
        for (SchemaVersion v : versions) {
            if (this.versions.put(v.number(), v) != null) {
                errors.add("Version v" + v.number() + " doppelt registriert");
            }
        }
        for (Migration m : migrations) {
            if (this.migrations.put(m.fromVersion(), m) != null) {
                errors.add("Migration ab v" + m.fromVersion() + " doppelt registriert");
            }
        }
        errors.addAll(SchemaChecks.check(this.versions, this.migrations));
        if (!errors.isEmpty()) {
            throw new SchemaDefinitionException(errors);
        }
    }

    public int latestVersion() {
        return versions.lastKey();
    }

    public int oldestVersion() {
        return versions.firstKey();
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
            doc = migrations.get(v - 1).down(doc);
        }
        return doc;
    }

    /** {@code up(doc, K→N)}: Dokument der Version K in die neueste Version übersetzen. */
    public ObjectNode toLatest(JsonNode doc, int k) {
        version(k);
        ObjectNode result = asObject(doc).deepCopy();
        for (int v = k; v < latestVersion(); v++) {
            result = migrations.get(v).up(result);
        }
        return result;
    }

    /**
     * Felder der neuesten Version, für die {@code up(down(x, K), K)} den Wert exakt wiederherstellt: sichtbar
     * in vK oder verlustfrei (map) auf vK-Felder abgebildet. Ausgenommen sind hidden (drop) und lossy Felder.
     */
    public Set<String> roundTripStableFields(int k) {
        version(k);
        Set<String> stable = new LinkedHashSet<>();
        for (FieldDeclaration f : latest().fields()) {
            if (isStable(f, k)) {
                stable.add(f.name());
            }
        }
        return stable;
    }

    private boolean isStable(FieldDeclaration f, int k) {
        if (f.since() <= k) {
            return true;
        }
        if (f.down().kind() != DownKind.MAP || f.replaces().isEmpty()) {
            return false;
        }
        SchemaVersion before = versions.get(f.since() - 1);
        return f.replaces().stream()
                .allMatch(r -> before.field(r).map(rf -> isStable(rf, k)).orElse(false));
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

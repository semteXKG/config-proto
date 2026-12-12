package com.example.configproto.engine;

import com.example.configproto.engine.DefaultSpec.Derived;
import com.example.configproto.engine.DefaultSpec.None;
import com.example.configproto.engine.DownSpec.DownKind;
import com.example.configproto.engine.FieldType.EnumType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;

/**
 * Prüfregeln für Schema-Deklarationen, ausgeführt beim Start (später in CI). Liefert alle Fehler auf einmal.
 */
final class SchemaChecks {

    private SchemaChecks() {
    }

    static List<String> check(NavigableMap<Integer, SchemaVersion> versions, Map<Integer, Migration> migrations) {
        List<String> errors = new ArrayList<>();
        if (versions.isEmpty()) {
            errors.add("Keine Schema-Versionen registriert");
            return errors;
        }
        int expected = versions.firstKey();
        for (int v : versions.keySet()) {
            if (v != expected) {
                errors.add("Versionen sind nicht lückenlos: v" + expected + " fehlt");
                expected = v;
            }
            expected++;
        }
        for (int v = versions.firstKey(); v < versions.lastKey(); v++) {
            Migration m = migrations.get(v);
            if (m == null) {
                errors.add("Migration v" + v + "→v" + (v + 1) + " fehlt");
            } else if (m.toVersion() != v + 1) {
                errors.add("Migration ab v" + v + " muss nach v" + (v + 1) + " führen");
            }
        }
        SchemaVersion first = versions.firstEntry().getValue();
        for (FieldDeclaration f : first.fields()) {
            if (f.since() != first.number()) {
                errors.add("v" + first.number() + "." + f.name() + ": since muss " + first.number() + " sein");
            }
        }
        for (SchemaVersion current : versions.values()) {
            SchemaVersion previous = versions.get(current.number() - 1);
            if (previous != null) {
                checkVersion(previous, current, errors);
            }
        }
        return errors;
    }

    private static void checkVersion(SchemaVersion prev, SchemaVersion cur, List<String> errors) {
        String at = "v" + cur.number();
        Set<String> replacedHere = new HashSet<>();

        for (FieldDeclaration f : cur.fields()) {
            String id = at + "." + f.name();
            boolean isNew = !prev.has(f.name());

            if (isNew && f.since() != cur.number()) {
                errors.add(id + ": neues Feld muss since: " + cur.number() + " deklarieren");
            }
            if (!isNew && f.since() != prev.field(f.name()).orElseThrow().since()) {
                errors.add(id + ": since darf sich nicht ändern");
            }

            if (isNew) {
                // Regel 1: required ohne static/derived Default nur mit creatableFromOlder: false
                if (f.required() && f.defaultSpec() instanceof None && f.creatableFromOlder()) {
                    errors.add(id + ": required ohne static/derived Default ist nur mit creatableFromOlder: false erlaubt");
                }
                // Regel 2: derived → down: drop
                if (f.defaultSpec() instanceof Derived d) {
                    checkDerived(id, f, d, prev, cur, errors);
                }
                // Regel 3: lossy nur in Major-Versionen
                if (f.down().kind() == DownKind.LOSSY && !cur.major()) {
                    errors.add(id + ": down: lossy erfordert eine Major-Version");
                }
                for (String r : f.replaces()) {
                    if (!prev.has(r)) {
                        errors.add(id + ": ersetztes Feld '" + r + "' existiert in v" + prev.number() + " nicht");
                    } else if (cur.has(r)) {
                        errors.add(id + ": ersetztes Feld '" + r + "' existiert in " + at + " weiter");
                    }
                    replacedHere.add(r);
                }
                if (!f.replaces().isEmpty() && f.down().kind() == DownKind.DROP) {
                    errors.add(id + ": ersetzt " + f.replaces() + " und braucht daher down: map oder lossy");
                }
                // Regel 4 (Ersatz eines Enum-Feldes): jeder Wert braucht ein Mapping
                if (f.type() instanceof EnumType e) {
                    Optional<EnumType> replacedEnum = f.replaces().stream()
                            .map(prev::field).flatMap(Optional::stream)
                            .map(FieldDeclaration::type)
                            .filter(EnumType.class::isInstance).map(EnumType.class::cast)
                            .findFirst();
                    replacedEnum.ifPresent(old -> checkEnumMapping(id, e.values(), f, old, errors));
                }
            } else {
                // Regel 4 (Enum-Erweiterung): jeder neue Wert braucht ein Mapping
                FieldDeclaration old = prev.field(f.name()).orElseThrow();
                if (f.type() instanceof EnumType e && old.type() instanceof EnumType oldEnum) {
                    List<String> added = e.values().stream().filter(v -> !oldEnum.values().contains(v)).toList();
                    checkEnumMapping(id, added, f, oldEnum, errors);
                }
            }
        }

        for (FieldDeclaration p : prev.fields()) {
            if (!cur.has(p.name()) && !replacedHere.contains(p.name()) && !cur.major()) {
                errors.add(at + ": Feld '" + p.name() + "' entfällt ohne replaces – nur in einer Major-Version erlaubt");
            }
        }
    }

    private static void checkDerived(String id, FieldDeclaration f, Derived d, SchemaVersion prev,
                                     SchemaVersion cur, List<String> errors) {
        List<String> vanished = d.sources().stream().filter(s -> !cur.has(s)).toList();
        if (vanished.isEmpty()) {
            if (f.down().kind() != DownKind.DROP) {
                errors.add(id + ": derived-Feld muss down: drop haben, sonst propagieren Änderungen an "
                        + d.sources() + " nie");
            }
            return;
        }
        // Die Quellfelder verschwinden in dieser Version: das Feld ersetzt sie und muss sie beim down
        // rekonstruieren (map oder lossy).
        for (String s : vanished) {
            if (!prev.has(s)) {
                errors.add(id + ": Quellfeld '" + s + "' existiert weder in v" + prev.number() + " noch in v"
                        + cur.number());
            } else if (!f.replaces().contains(s)) {
                errors.add(id + ": derived aus entfallenem Feld '" + s + "' muss es in replaces deklarieren");
            }
        }
    }

    private static void checkEnumMapping(String id, List<String> values, FieldDeclaration f, EnumType old,
                                         List<String> errors) {
        for (String value : values) {
            String target = f.enumDownMapping().get(value);
            if (target == null) {
                errors.add(id + ": Enum-Wert '" + value + "' braucht ein down-Mapping");
            } else if (!old.values().contains(target)) {
                errors.add(id + ": down-Mapping '" + value + "' → '" + target + "' zeigt auf keinen alten Wert "
                        + old.values());
            }
        }
    }
}

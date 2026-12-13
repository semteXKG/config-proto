package com.example.configproto.engine;

import com.example.configproto.engine.DefaultSpec.Derived;
import com.example.configproto.engine.DefaultSpec.None;
import com.example.configproto.engine.DefaultSpec.Static;
import com.example.configproto.engine.DownSpec.DownKind;
import com.example.configproto.engine.FieldType.ArrayType;
import com.example.configproto.engine.FieldType.EnumType;
import com.example.configproto.engine.FieldType.IntType;
import com.example.configproto.engine.FieldType.ObjectType;
import com.example.configproto.engine.FieldType.StringType;
import com.example.configproto.engine.MigrationSteps.Compute;
import com.example.configproto.engine.MigrationSteps.Scale;
import com.example.configproto.engine.MigrationSteps.Step;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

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
            if (m != null && m.toVersion() != v + 1) {
                errors.add("Migration ab v" + v + " muss nach v" + (v + 1) + " führen");
            }
        }
        for (int v : migrations.keySet()) {
            if (!versions.containsKey(v) || !versions.containsKey(v + 1)) {
                errors.add("Migration v" + v + "→v" + (v + 1) + " gehört zu keinem registrierten Schritt");
            }
        }
        SchemaVersion first = versions.firstEntry().getValue();
        for (FieldDeclaration f : first.fields()) {
            if (f.since() != first.number()) {
                errors.add("v" + first.number() + "." + f.name() + ": since muss " + first.number() + " sein");
            }
            if (f.defaultSpec() instanceof Derived || !f.replaces().isEmpty()) {
                errors.add("v" + first.number() + "." + f.name()
                        + ": in der ersten Version gibt es nichts abzuleiten oder zu ersetzen");
            }
        }
        if (!first.migration().equals(MigrationSteps.NONE)) {
            errors.add("v" + first.number() + ".migration: in der ersten Version gibt es nichts umzurechnen");
        }
        for (SchemaVersion current : versions.values()) {
            for (FieldDeclaration f : current.fields()) {
                if (!f.enumOverwritableFromOlder() && !(f.type() instanceof EnumType)) {
                    errors.add("v" + current.number() + "." + f.name()
                            + ": enumOverwritableFromOlder: false gilt nur für Enum-Felder");
                }
            }
            SchemaVersion previous = versions.get(current.number() - 1);
            current.fields().stream()
                    .filter(f -> previous == null || !previous.field(f.name()).equals(Optional.of(f)))
                    .forEach(f -> checkValues("v" + current.number() + "." + f.name(), f, errors));
            if (previous != null) {
                checkVersion(previous, current, errors);
                checkDerivable(previous, current, migrations.containsKey(previous.number()), errors);
                checkSteps(previous, current, migrations.containsKey(previous.number()), errors);
            }
        }
        versions.values().forEach(v -> checkRetire(v, versions.firstKey(), errors));
        int supportedFrom = checkSupportedFrom(versions, errors);
        checkRequiredStaysReadable(versions, migrations.keySet(), supportedFrom, errors);
        return errors;
    }

    private static void checkRetire(SchemaVersion version, int first, List<String> errors) {
        RetirePlan plan = version.retire();
        if (plan == null) {
            return;
        }
        String at = "v" + version.number() + ".retire";
        if (plan.olderThan() <= first || plan.olderThan() > version.number()) {
            errors.add(at + ".olderThan: muss zwischen " + (first + 1) + " und " + version.number()
                    + " liegen und betrifft alle Versionen davor, war " + plan.olderThan());
        }
        if (!new VersionPolicy(VersionStatus.SUPPORTED, plan.deprecatedFrom(), plan.readOnlyFrom(), plan.goneFrom())
                .isInOrder()) {
            errors.add(at + ": die Reihenfolge muss deprecatedFrom, readOnlyFrom, goneFrom sein");
        }
    }

    /** @return älteste noch unterstützte Version, soweit gültig angegeben */
    private static int checkSupportedFrom(NavigableMap<Integer, SchemaVersion> versions, List<String> errors) {
        int limit = versions.firstKey();
        int limitedIn = limit;
        for (SchemaVersion v : versions.values()) {
            Integer from = v.supportedFrom();
            if (from == null) {
                continue;
            }
            String at = "v" + v.number() + ".supportedFrom";
            if (from < 1 || from > v.number()) {
                errors.add(at + ": muss zwischen 1 und " + v.number() + " liegen, war " + from);
            } else if (from < limit && limitedIn > versions.firstKey()) {
                errors.add(at + ": v" + from + " ist seit v" + limitedIn + " abgeschaltet und lässt sich nicht "
                        + "wieder aufnehmen");
            } else if (from > limit) {
                if (!v.major()) {
                    errors.add(at + ": schaltet ältere Versionen ab und erfordert eine Major-Version");
                }
                limit = from;
                limitedIn = v.number();
            }
        }
        return limit;
    }

    /**
     * Ein Client, dessen Version ein Pflichtfeld hat, muss es auch lesen können. Sonst bekäme er unvollständige Dokumente
     * und könnte nichts mehr schreiben, obwohl seine Version als unterstützt gilt.
     */
    private static void checkRequiredStaysReadable(NavigableMap<Integer, SchemaVersion> versions, Set<Integer> ownMigrations,
                                                   int supportedFrom, List<String> errors) {
        // Fehler zusammengefasst je Feld und Version, in der es verloren geht
        Map<String, List<Integer>> affected = new LinkedHashMap<>();
        for (SchemaVersion v : versions.tailMap(supportedFrom).values()) {
            for (FieldDeclaration f : v.fields()) {
                if (f.required() && !(f.defaultSpec() instanceof Static)) { // ein Default steht beim Lesen immer da
                    lostIn(f.name(), v.number(), versions, ownMigrations).ifPresent(lost -> affected
                            .computeIfAbsent("v" + lost + ": '" + f.name() + "'", x -> new ArrayList<>()).add(v.number()));
                }
            }
        }
        affected.forEach((field, in) -> errors.add(field + " ist in "
                + in.stream().map(k -> "v" + k).collect(Collectors.joining(", "))
                + " Pflicht, hätte dort aber keinen Wert mehr. Entweder unter migration.down einen Ersatzwert setzen oder "
                + "mit \"supportedFrom\": " + (in.get(in.size() - 1) + 1) + " ältere Versionen abschalten"));
    }

    /** Version, ab der das Feld für Clients in {@code v} keinen Wert mehr bekommt; leer, wenn es immer einen geben kann. */
    private static Optional<Integer> lostIn(String name, int v, NavigableMap<Integer, SchemaVersion> versions,
                                            Set<Integer> ownMigrations) {
        SchemaVersion next = versions.get(v + 1);
        if (next == null || ownMigrations.contains(v) || MigrationSteps.targets(next.migration().down()).contains(name)) {
            return Optional.empty();
        }
        if (next.has(name)) {
            return lostIn(name, v + 1, versions, ownMigrations);
        }
        return next.fields().stream()
                .filter(f -> f.replaces().contains(name) && f.since() == v + 1 && f.down().kind() != DownKind.DROP)
                .findFirst()
                .map(f -> lostIn(f.name(), v + 1, versions, ownMigrations))
                .orElse(Optional.of(v + 1));
    }

    /** Enum-Werte und statische Defaults, auch in verschachtelten Objekten. */
    private static void checkValues(String id, FieldDeclaration f, List<String> errors) {
        int before = errors.size();
        checkType(id, f.type(), errors);
        if (f.type() instanceof EnumType e) {
            f.enumDownMapping().keySet().stream().filter(v -> !e.values().contains(v)).sorted().forEach(v ->
                    errors.add(id + ": enumDownMapping nennt '" + v + "', den Wert gibt es nicht in " + e.values()));
        }
        if (errors.size() == before && f.defaultSpec() instanceof Static s) {
            JsonNode doc = Json.object().set(f.name(), s.value());
            Validator.validate(doc, List.of(f)).forEach(v -> errors.add(id + ": default passt nicht zum Typ: " + v));
        }
    }

    private static void checkType(String id, FieldType type, List<String> errors) {
        switch (type) {
            case EnumType e -> {
                if (e.values().isEmpty() || new HashSet<>(e.values()).size() != e.values().size()) {
                    errors.add(id + ": enum braucht mindestens einen Wert und keine doppelten, war " + e.values());
                }
                if (e.values().contains(EnumType.UNKNOWN)) {
                    errors.add(id + ": " + EnumType.UNKNOWN + " ist reserviert und in jedem enum schon enthalten");
                }
            }
            case ObjectType o -> o.fields().forEach(f -> checkValues(id + "." + f.name(), f, errors));
            case ArrayType a -> checkType(id, a.element(), errors);
            case StringType s -> { }
            case IntType i -> { }
        }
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
                if (f.required() && f.defaultSpec() instanceof None && f.creatableFromOlder()
                        && !renamesRequiredField(f, prev, cur)) {
                    errors.add(id + ": required ohne static/derived Default ist nur mit creatableFromOlder: false erlaubt"
                            + " oder wenn es genau ein Pflichtfeld ohne Default umbenennt");
                }
                // Regel 2: derived → down: drop
                if (f.defaultSpec() instanceof Derived d) {
                    checkDerived(id, f, d, prev, cur, errors);
                }
                checkTextConversion(id, f, prev, cur, errors);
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
                // Regel 4 (Ersatz eines Enum-Feldes): Mappings müssen auf alte Werte zeigen. Was fehlt, ist für ältere
                // Versionen UNKNOWN_MIGRATION; dass alte Werte erhalten bleiben, prüft checkEnumUp.
                if (f.type() instanceof EnumType e && !DeclaredMigration.hasSteps(f, prev, cur)) {
                    Optional<EnumType> replacedEnum = f.replaces().stream()
                            .map(prev::field).flatMap(Optional::stream)
                            .map(FieldDeclaration::type)
                            .filter(EnumType.class::isInstance).map(EnumType.class::cast)
                            .findFirst();
                    replacedEnum.ifPresent(old -> checkEnumMapping(id, e.values(), f, old, errors));
                }
            } else {
                // Regel 4 (Enum-Erweiterung): ebenso
                FieldDeclaration old = prev.field(f.name()).orElseThrow();
                if (f.required() && !old.required() && !(f.defaultSpec() instanceof Static)) {
                    errors.add(id + ": war bisher optional und kann nur mit default zum Pflichtfeld werden");
                }
                if (f.type() instanceof EnumType e && old.type() instanceof EnumType oldEnum
                        && !DeclaredMigration.hasSteps(f, prev, cur)) {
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

    /**
     * Ob {@code f} ein Pflichtfeld unverändert oder per Enum-Mapping fortführt und deshalb auch aus älteren Versionen immer
     * einen Wert bekommt. Ein Default des alten Felds reicht dafür nicht, er steht nicht im gespeicherten Dokument.
     */
    private static boolean renamesRequiredField(FieldDeclaration f, SchemaVersion prev, SchemaVersion cur) {
        return f.replaces().size() == 1
                && f.down().kind() != DownKind.DROP
                && !DeclaredMigration.hasSteps(f, prev, cur)
                && DeclaredMigration.reasonForOwnCode(f, prev).isEmpty()
                && prev.field(f.replaces().get(0))
                        .filter(old -> old.required() && !(old.defaultSpec() instanceof Static)).isPresent();
    }

    /** Was die Engine nicht aus der Deklaration ableiten kann, braucht eine eigene Migration. */
    private static void checkDerivable(SchemaVersion prev, SchemaVersion cur, boolean hasOwnMigration,
                                       List<String> errors) {
        for (FieldDeclaration f : cur.fields()) {
            String id = "v" + cur.number() + "." + f.name();
            if (DeclaredMigration.hasSteps(f, prev, cur)) {
                continue; // siehe checkSteps
            }
            Optional<String> reason = DeclaredMigration.reasonForOwnCode(f, prev);
            if (reason.isPresent()) {
                if (!hasOwnMigration) {
                    errors.add(id + ": braucht eine eigene Migration v" + prev.number() + "→v" + cur.number()
                            + " (Block migration oder Java), denn " + reason.get());
                }
            } else {
                DeclaredMigration.enumMapping(f, prev).ifPresent(m -> checkEnumUp(id, m, errors));
            }
        }
    }

    /** {@link MigrationSteps}: passende Felder und Typen, und jedes umgerechnete Feld in beiden Richtungen. */
    private static void checkSteps(SchemaVersion prev, SchemaVersion cur, boolean hasOwnMigration,
                                   List<String> errors) {
        String at = "v" + cur.number();
        MigrationSteps steps = cur.migration();
        if (hasOwnMigration && !steps.equals(MigrationSteps.NONE)) {
            errors.add(at + ".migration: für diesen Schritt ist schon eine Java-Migration registriert");
        }
        checkDirection(at + ".migration.up", steps.up(), prev, cur, errors);
        checkDirection(at + ".migration.down", steps.down(), cur, prev, errors);

        Set<String> upTargets = MigrationSteps.targets(steps.up());
        Set<String> downTargets = MigrationSteps.targets(steps.down());
        Map<String, List<String>> replacedBy = new TreeMap<>();
        for (FieldDeclaration f : cur.fields()) {
            boolean existing = prev.has(f.name());
            if (!existing) {
                f.replaces().forEach(r -> replacedBy.computeIfAbsent(r, x -> new ArrayList<>()).add(f.name()));
            }
            if (!DeclaredMigration.hasSteps(f, prev, cur)) {
                continue;
            }
            String id = at + "." + f.name();
            List<String> old = DeclaredMigration.predecessors(f, prev);
            DownKind down = f.down().kind();
            if (!existing && (f.defaultSpec() instanceof Derived || f.down().pattern() != null)) {
                errors.add(id + ": derived bzw. downPattern und migration schließen sich aus");
            }
            if (!f.enumDownMapping().isEmpty() || !f.enumUpMapping().isEmpty()) {
                errors.add(id + ": enumDownMapping bzw. enumUpMapping und migration schließen sich aus");
            }
            if (!upTargets.contains(f.name())) {
                errors.add(id + ": migration.down setzt " + old + ", aber migration.up setzt " + f.name() + " nicht");
            }
            if (down == DownKind.DROP) {
                if (existing) {
                    errors.add(id + ": wird umgerechnet und braucht down: map oder lossy");
                }
                continue;
            }
            if (existing && down == DownKind.LOSSY && !cur.major()) {
                errors.add(id + ": down: lossy erfordert eine Major-Version");
            }
            if (old.isEmpty()) {
                errors.add(id + ": down: " + down.name().toLowerCase() + " braucht replaces");
            }
            List<String> missing = old.stream().filter(o -> !downTargets.contains(o)).toList();
            if (!missing.isEmpty()) {
                errors.add(id + ": migration.up setzt " + f.name() + ", aber migration.down setzt " + missing + " nicht");
            }
            boolean rounds = steps.down().stream().anyMatch(
                    s -> s instanceof Scale scale && scale.mayRound() && old.contains(scale.target()));
            if (rounds && down == DownKind.MAP) {
                errors.add(id + ": migration.down rundet, das braucht down: lossy");
            }
        }
        replacedBy.forEach((old, by) -> {
            if (by.size() > 1 && !hasOwnMigration && !upTargets.containsAll(by)) {
                errors.add(at + ": " + by + " ersetzen alle '" + old + "', das braucht Schritte in migration für jedes davon");
            }
        });
    }

    private static void checkDirection(String at, List<Step> steps, SchemaVersion from, SchemaVersion to,
                                       List<String> errors) {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            String id = at + "[" + i + "]";
            checkStepFields(id, step, step.sources(), from, errors);
            checkStepFields(id, step, step.targets(), to, errors);
            if (step instanceof Compute compute) {
                compute.expression().unknownField(Compute.names(from)).ifPresent(name ->
                        errors.add(id + ".expr: Feld '" + name + "' gibt es in v" + from.number() + " nicht"));
            }
            for (String target : step.targets()) {
                if (!seen.add(target)) {
                    errors.add(id + ": '" + target + "' wird mehrfach gesetzt");
                }
            }
        }
    }

    private static void checkStepFields(String id, Step step, Set<String> names, SchemaVersion version,
                                        List<String> errors) {
        for (String name : names) {
            Optional<FieldDeclaration> field = version.field(name);
            if (field.isEmpty()) {
                errors.add(id + ": Feld '" + name + "' gibt es in v" + version.number() + " nicht");
            } else if (step instanceof Scale && !(field.get().type() instanceof IntType)) {
                errors.add(id + ": scale geht nur mit int, '" + name + "' ist das in v" + version.number() + " nicht");
            } else if (!(step instanceof Compute)) {
                checkScalar(id, field.get(), errors);
            }
        }
    }

    private static void checkEnumUp(String id, EnumMapping mapping, List<String> errors) {
        mapping.field().enumUpMapping().keySet().stream().filter(v -> !mapping.oldType().values().contains(v)).sorted()
                .forEach(v -> errors.add(id + ": enumUpMapping nennt '" + v + "', den Wert gab es vorher nicht in "
                        + mapping.oldType().values()));
        for (String old : mapping.oldType().values()) {
            List<String> candidates = mapping.sourcesOf(old);
            Optional<String> target = mapping.up(old);
            if (target.isEmpty()) {
                errors.add(id + ": alter Enum-Wert '" + old + "' braucht ein enumUpMapping ("
                        + (candidates.isEmpty() ? "kein neuer Wert bildet per enumDownMapping darauf ab"
                                : "mehrdeutig: " + candidates) + ")");
            } else if (!mapping.newType().values().contains(target.get())) {
                errors.add(id + ": enumUpMapping '" + old + "' → '" + target.get() + "' zeigt auf keinen neuen Wert "
                        + mapping.newType().values());
            } else if (!candidates.isEmpty() && !candidates.contains(target.get())) {
                errors.add(id + ": enumUpMapping '" + old + "' → '" + target.get()
                        + "' widerspricht dem down-Mapping, erlaubt: " + candidates);
            } else if (mapping.down(target.get()).equals(EnumType.UNKNOWN)) {
                errors.add(id + ": '" + old + "' wird zu '" + target.get() + "', käme für ältere Versionen aber als "
                        + EnumType.UNKNOWN + " zurück. Nötig ist ein enumDownMapping '" + target.get() + "' → '" + old + "'");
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

    /** {@link Template} (up) und {@link DownSpec#pattern()} (down) müssen zu den beteiligten Feldern passen. */
    private static void checkTextConversion(String id, FieldDeclaration f, SchemaVersion prev, SchemaVersion cur,
                                            List<String> errors) {
        Template template = f.defaultSpec() instanceof Derived d ? d.template() : null;
        if (template != null) {
            if (!(f.type() instanceof StringType)) {
                errors.add(id + ": derived ergibt Text, der Typ muss string sein");
            }
            for (String s : template.sources()) {
                if (cur.has(s) && !prev.has(s)) {
                    errors.add(id + ": derived aus '" + s + "' geht nicht, das Feld gibt es in v" + prev.number()
                            + " noch nicht");
                }
                prev.field(s).ifPresent(source -> checkScalar(id, source, errors));
            }
        }
        String pattern = f.down().pattern();
        if (pattern == null) {
            return;
        }
        if (template == null) {
            errors.add(id + ": downPattern braucht derived als Gegenrichtung");
        }
        if (f.down().kind() == DownKind.DROP) {
            errors.add(id + ": downPattern passt nicht zu down: drop, nötig ist map oder lossy");
        }
        Set<String> groups = Pattern.compile(pattern).namedGroups().keySet();
        if (!groups.equals(Set.copyOf(f.replaces()))) {
            errors.add(id + ": downPattern braucht genau eine benannte Gruppe je ersetztem Feld " + f.replaces()
                    + ", hat aber " + groups);
        }
        f.replaces().forEach(r -> prev.field(r).ifPresent(target -> checkScalar(id, target, errors)));
    }

    private static void checkScalar(String id, FieldDeclaration other, List<String> errors) {
        if (other.type() instanceof ObjectType || other.type() instanceof ArrayType) {
            errors.add(id + ": '" + other.name() + "' ist kein einfacher Wert und lässt sich nicht in Text umwandeln");
        }
    }

    private static void checkEnumMapping(String id, List<String> values, FieldDeclaration f, EnumType old,
                                         List<String> errors) {
        for (String value : values) {
            String target = f.enumDownMapping().get(value);
            if (target != null && !target.equals(EnumType.UNKNOWN) && !old.values().contains(target)) {
                errors.add(id + ": down-Mapping '" + value + "' → '" + target + "' zeigt auf keinen alten Wert "
                        + old.values());
            }
        }
    }
}

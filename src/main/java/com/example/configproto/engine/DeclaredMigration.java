package com.example.configproto.engine;

import com.example.configproto.engine.DownSpec.DownKind;
import com.example.configproto.engine.FieldType.EnumType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Vollständige Migration eines Schritts v→v+1, abgeleitet aus den Deklarationen beider Versionen.
 *
 * <p>Ohne eigenen Code gehen: Feld entfernen ({@code down: drop}), umbenennen ({@code replaces} mit gleichem
 * Typ und {@code down: map}), Enum-Werte abbilden ({@code enumDownMapping}) und Text aus anderen Feldern
 * zusammensetzen ({@link Template}, zurück per {@link DownSpec#pattern()}). Felder, die {@link MigrationSteps}
 * setzt, werden allein dort umgerechnet. Alles andere braucht eine eigene
 * {@link Migration}. Sie läuft zuerst und sieht damit das vollständige Dokument der Ausgangsversion; danach
 * erledigt die Ableitung den Rest.
 *
 * <p>Bleibt am Ende ein Feld übrig, das die Zielversion nicht kennt, widersprechen sich Code und Deklaration.
 * Das ist ein Programmierfehler und wird nicht still bereinigt.
 */
final class DeclaredMigration implements Migration {

    private final SchemaVersion prev;
    private final SchemaVersion cur;
    private final Migration own;
    private final List<Consumer<ObjectNode>> up = new ArrayList<>();
    private final List<Consumer<ObjectNode>> down = new ArrayList<>();

    /** @param own eigene Migration für das, was die Deklarationen nicht ausdrücken, oder {@code null} */
    DeclaredMigration(SchemaVersion prev, SchemaVersion cur, Migration own) {
        this.prev = prev;
        this.cur = cur;
        this.own = own;

        Set<String> replaced = new HashSet<>();
        List<Consumer<ObjectNode>> cleanup = new ArrayList<>();
        // Vorlagen zuerst: sie brauchen die Quellfelder, bevor andere Schritte sie umbenennen oder entfernen.
        for (FieldDeclaration f : cur.fields()) {
            templateOf(f, prev, cur).ifPresent(t -> {
                up.add(doc -> {
                    if (isAbsent(doc.get(f.name()))) {
                        t.render(doc).ifPresent(text -> doc.put(f.name(), text));
                    }
                });
                cleanup.add(doc -> doc.remove(f.replaces()));
            });
        }
        for (FieldDeclaration f : cur.fields()) {
            replaced.addAll(f.replaces());
            if (hasSteps(f, prev, cur)) {
                // Die Werte selbst kommen aus den Schritten, hier verschwinden nur die abgelösten Felder.
                if (!prev.has(f.name())) {
                    cleanup.add(doc -> doc.remove(f.replaces()));
                    down.add(doc -> doc.remove(f.name()));
                }
                continue;
            }
            if (reasonForOwnCode(f, prev).isPresent()) {
                continue;
            }
            if (f.down().pattern() != null && !prev.has(f.name())) {
                MigrationSteps.Split split = new MigrationSteps.Split(f.name(), f.down().pattern());
                down.add(doc -> {
                    ObjectNode parts = Json.object();
                    split.run(doc, cur, prev, parts);
                    doc.remove(f.name());
                    doc.setAll(parts);
                });
                continue;
            }
            Optional<EnumMapping> mapping = enumMapping(f, prev);
            if (mapping.isPresent()) {
                EnumMapping m = mapping.get();
                String oldName = m.sameField() ? f.name() : f.replaces().get(0);
                up.add(move(oldName, f.name(), mapValue(oldName, m::up)));
                down.add(move(f.name(), oldName, mapValue(f.name(), v -> Optional.of(m.down(v)))));
            } else if (!prev.has(f.name())) {
                if (f.down().kind() == DownKind.DROP) {
                    down.add(doc -> doc.remove(f.name()));
                } else {
                    String oldName = f.replaces().get(0);
                    up.add(move(oldName, f.name(), UnaryOperator.identity()));
                    down.add(move(f.name(), oldName, UnaryOperator.identity()));
                }
            }
        }
        for (FieldDeclaration p : prev.fields()) {
            if (!cur.has(p.name()) && !replaced.contains(p.name())) {
                // Ersatzlos entfallen: ein alter Client, der es ändert, scheitert am Fidelity-Check (422).
                up.add(doc -> doc.remove(p.name()));
            }
        }
        up.addAll(cleanup);
    }

    /** Vorlage, nach der die Engine {@code f} beim Schritt von {@code prev} berechnet. */
    private static Optional<Template> templateOf(FieldDeclaration f, SchemaVersion prev, SchemaVersion cur) {
        return !prev.has(f.name()) && f.defaultSpec() instanceof DefaultSpec.Derived d
                && !hasSteps(f, prev, cur) && reasonForOwnCode(f, prev).isEmpty() ? Optional.of(d.template()) : Optional.empty();
    }

    private static boolean isAbsent(JsonNode value) {
        return value == null || value.isNull();
    }

    /** Felder der Vorgängerversion, an deren Stelle {@code f} steht: es selbst oder die ersetzten. */
    static List<String> predecessors(FieldDeclaration f, SchemaVersion prev) {
        return prev.has(f.name()) ? List.of(f.name()) : f.replaces();
    }

    /** Ob {@code f} in mindestens einer Richtung von {@link SchemaVersion#migration()} umgerechnet wird. */
    static boolean hasSteps(FieldDeclaration f, SchemaVersion prev, SchemaVersion cur) {
        return MigrationSteps.targets(cur.migration().up()).contains(f.name())
                || !Collections.disjoint(MigrationSteps.targets(cur.migration().down()), predecessors(f, prev));
    }

    /** Warum {@code f} beim Schritt von {@code prev} nicht aus der Deklaration ableitbar ist; leer, wenn doch. */
    static Optional<String> reasonForOwnCode(FieldDeclaration f, SchemaVersion prev) {
        Optional<FieldDeclaration> old = prev.field(f.name());
        if (old.isPresent()) {
            boolean derivable = old.get().type().equals(f.type()) || enumMapping(f, prev).isPresent();
            return derivable ? Optional.empty() : Optional.of("der Typ ändert sich");
        }
        if (f.defaultSpec() instanceof DefaultSpec.Derived d) {
            if (d.template() == null) {
                return Optional.of("der Wert wird aus " + d.sources() + " berechnet");
            }
            return f.down().kind() == DownKind.DROP || f.down().pattern() != null ? Optional.empty()
                    : Optional.of("für down: " + f.down().kind() + " fehlt ein downPattern");
        }
        if (f.down().kind() == DownKind.DROP || enumMapping(f, prev).isPresent()) {
            return Optional.empty();
        }
        boolean rename = f.down().kind() == DownKind.MAP && f.replaces().size() == 1
                && prev.field(f.replaces().get(0)).filter(r -> r.type().equals(f.type())).isPresent();
        return rename ? Optional.empty()
                : Optional.of("down: " + f.down().kind() + " ist hier weder Umbenennung noch Enum-Mapping");
    }

    /** Enum-Abbildung auf das Vorgängerfeld; leer, wenn keine Enums beteiligt sind oder sich nichts ändert. */
    static Optional<EnumMapping> enumMapping(FieldDeclaration f, SchemaVersion prev) {
        boolean sameField = prev.has(f.name());
        if (!sameField && f.replaces().size() != 1) {
            return Optional.empty();
        }
        FieldType oldType = prev.field(sameField ? f.name() : f.replaces().get(0))
                .map(FieldDeclaration::type).orElse(null);
        if (f.type() instanceof EnumType n && oldType instanceof EnumType o && !(sameField && n.equals(o))) {
            return Optional.of(new EnumMapping(f, o, n, sameField));
        }
        return Optional.empty();
    }

    /**
     * Felder der Vorgängerversion, die den Wert von {@code f} verlustfrei tragen; leer, wenn {@code f} dort
     * unsichtbar ist oder beim down Information verliert.
     */
    static Optional<List<String>> losslessCarriers(FieldDeclaration f, SchemaVersion prev, SchemaVersion cur) {
        if (hasSteps(f, prev, cur)) {
            List<String> before = predecessors(f, prev);
            return f.down().kind() == DownKind.MAP && !before.isEmpty() ? Optional.of(before) : Optional.empty();
        }
        if (!enumMapping(f, prev).map(EnumMapping::isLossless).orElse(true)) {
            return Optional.empty();
        }
        boolean mapped = f.down().kind() == DownKind.MAP;
        Optional<FieldDeclaration> old = prev.field(f.name());
        if (old.isPresent()) {
            boolean kept = mapped || reasonForOwnCode(f, prev).isEmpty();
            return kept ? Optional.of(List.of(f.name())) : Optional.empty();
        }
        return mapped && !f.replaces().isEmpty() ? Optional.of(f.replaces()) : Optional.empty();
    }

    @Override
    public int fromVersion() {
        return prev.number();
    }

    @Override
    public ObjectNode up(ObjectNode doc) {
        return run(own == null ? null : own::up, up, cur.migration().up(), doc, prev, cur);
    }

    @Override
    public ObjectNode down(ObjectNode doc) {
        return run(own == null ? null : own::down, down, cur.migration().down(), doc, cur, prev);
    }

    private static ObjectNode run(UnaryOperator<ObjectNode> own, List<Consumer<ObjectNode>> derived,
                                  List<MigrationSteps.Step> steps, ObjectNode doc, SchemaVersion from,
                                  SchemaVersion to) {
        ObjectNode computed = MigrationSteps.run(steps, doc, from, to);
        ObjectNode result = doc.deepCopy();
        if (own != null) {
            result = own.apply(result);
        }
        for (Consumer<ObjectNode> step : derived) {
            step.accept(result);
        }
        for (String target : MigrationSteps.targets(steps)) {
            if (computed.has(target)) {
                result.set(target, computed.get(target));
            } else {
                result.remove(target); // ein alter Wert gleichen Namens gilt in der Zielversion nicht mehr
            }
        }
        List<String> leftover = new ArrayList<>();
        result.fieldNames().forEachRemaining(name -> {
            if (!to.has(name)) {
                leftover.add(name);
            }
        });
        if (!leftover.isEmpty()) {
            throw new IllegalStateException("Migration v" + from.number() + "→v" + to.number()
                    + " lässt Felder zurück, die v" + to.number() + " nicht kennt: " + leftover);
        }
        return result;
    }

    /** Wert von {@code from} nach {@code to} übertragen. Hat die eigene Migration {@code to} schon gesetzt, gilt das. */
    private static Consumer<ObjectNode> move(String from, String to, UnaryOperator<JsonNode> convert) {
        return doc -> {
            JsonNode value = doc.get(from);
            if (value == null) {
                return;
            }
            boolean alreadySet = !from.equals(to) && doc.has(to);
            if (!from.equals(to)) {
                doc.remove(from);
            }
            if (!alreadySet) {
                doc.set(to, value.isNull() ? value : convert.apply(value));
            }
        };
    }

    private static UnaryOperator<JsonNode> mapValue(String field, Function<String, Optional<String>> mapping) {
        return value -> mapping.apply(value.asText()).map(TextNode::valueOf).orElseThrow(() ->
                new IllegalStateException(field + ": Enum-Wert " + value + " hat kein Mapping"));
    }
}

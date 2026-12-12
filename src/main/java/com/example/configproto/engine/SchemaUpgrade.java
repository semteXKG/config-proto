package com.example.configproto.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Hebt ein gespeichertes Dokument in eine neu hinzugekommene Version. Nötig, weil immer in der neuesten Version
 * gespeichert wird. Prüft dabei, dass die bisher neueste Version danach noch dasselbe sieht und das Ergebnis in der
 * neuen Version gültig ist.
 */
public final class SchemaUpgrade {

    private SchemaUpgrade() {
    }

    /**
     * @param from       Pipeline bis zur bisher neuesten Version vN
     * @param to         Pipeline bis vN+1
     * @param stored     Dokument in vN; bleibt unverändert
     * @param violations hier landet, was verloren ginge oder ungültig wäre; Pfade in vN bzw. vN+1
     * @return Dokument in vN+1; unbrauchbar, wenn {@code violations} etwas enthält
     */
    public static ObjectNode lift(WritePipeline from, WritePipeline to, JsonNode stored, List<Violation> violations) {
        try {
            return liftChecked(from, to, stored, violations);
        } catch (MigrationException e) {
            violations.add(e.violation());
            return Json.object();
        }
    }

    private static ObjectNode liftChecked(WritePipeline from, WritePipeline to, JsonNode stored,
                                          List<Violation> violations) {
        int n = from.registry().latestVersion();
        SchemaVersion next = to.registry().latest();
        ObjectNode lifted = to.registry().toLatest(stored, n);
        WritePipeline.materializeDefaults(lifted, next);

        // Was die neue Version ausdrücklich entfernt, darf verschwinden. Alles andere nicht.
        Set<String> mustSurvive = new HashSet<>();
        for (FieldDeclaration f : next.fields()) {
            mustSurvive.add(f.name());
            mustSurvive.addAll(f.replaces());
        }
        for (Op op : JsonDiff.diff(from.view(stored, n), to.view(lifted, n))) {
            if (mustSurvive.contains(op.path().topLevelField())) {
                violations.add(new Violation(op.path().toString(), "Wert " + Json.render(op.from())
                        + " wäre in v" + next.number() + " nicht erhalten (danach: " + Json.render(op.to()) + ")"));
            }
        }
        for (Violation v : Validator.validate(Normalizer.normalize(lifted, next.fields()), next.fields())) {
            violations.add(new Violation(v.path(), v.message() + " (in v" + next.number() + ")"));
        }
        return lifted;
    }
}

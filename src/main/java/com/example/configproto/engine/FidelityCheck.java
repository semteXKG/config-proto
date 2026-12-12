package com.example.configproto.engine;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Prüft, ob der Client nach dem Write das liest, was er geschrieben hat ({@code echo = normalize(down(result,K),K)}).
 *
 * <ol>
 *   <li>Wie in SPEC.md: für jeden geänderten Pfad {@code p} muss {@code echo[p] == w'[p]} gelten.</li>
 *   <li>Zusätzlich für alle <em>nicht</em> geänderten Pfade: weicht {@code echo} von {@code w'} ab, muss das
 *       am aktuellen Stand liegen (parallele Änderung anderer), nicht am Write. Sonst hat eine verlustbehaftete
 *       Lens einen Nachbarwert zerstört (z.B. {@code host} löschen nimmt {@code port} mit).</li>
 * </ol>
 * Bei {@link ConflictPolicy#STORED_WINS} darf ein geänderter Pfad auch den aktuell gespeicherten Wert zeigen.
 */
public final class FidelityCheck {

    private FidelityCheck() {
    }

    /**
     * @param base       base' (normalisiert, vK)
     * @param written    w' (normalisiert, vK)
     * @param echo       normalize(down(result, K), K)
     * @param storedView normalize(down(stored, K), K), bei Create {@code null}
     */
    public static List<Violation> check(JsonNode base, JsonNode written, JsonNode echo, JsonNode storedView,
                                        boolean storedWon, int latestVersion) {
        List<Violation> out = new ArrayList<>();
        Set<DocPath> changed = JsonDiff.paths(JsonDiff.diff(base, written));

        for (DocPath p : changed) {
            JsonNode e = p.get(echo);
            if (Json.same(e, p.get(written))) {
                continue;
            }
            if (storedWon && storedView != null && Json.same(e, p.get(storedView))) {
                continue;
            }
            out.add(new Violation(p.toString(), "Änderung an " + p + " ist in v" + latestVersion
                    + " nicht darstellbar (geschrieben: " + Json.render(p.get(written))
                    + ", ergäbe: " + Json.render(e) + ")"));
        }

        for (DocPath p : JsonDiff.paths(JsonDiff.diff(written, echo))) {
            if (overlaps(p, changed)) {
                continue;
            }
            JsonNode e = p.get(echo);
            if (storedView != null && Json.same(e, p.get(storedView))) {
                continue;
            }
            out.add(new Violation(p.toString(), "Nebenwirkung: " + p + " würde sich von "
                    + Json.render(p.get(written)) + " zu " + Json.render(e)
                    + " ändern, obwohl es nicht geändert wurde (in v" + latestVersion + " nicht darstellbar)"));
        }
        return out;
    }

    private static boolean overlaps(DocPath p, Set<DocPath> changed) {
        return changed.stream().anyMatch(c -> p.startsWith(c) || c.startsWith(p));
    }
}

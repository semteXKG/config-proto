package com.example.configproto.engine;

import com.example.configproto.engine.SchemaRegistry.Overwrite;
import com.example.configproto.engine.UnprocessableException.Kind;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Der Schreib-Algorithmus aus SPEC.md. Rein funktional: liest nichts, speichert nichts, sondern berechnet aus
 * {@code stored}, optional {@code revision} (If-Match) und dem Client-Dokument {@code w} den neuen Stand.
 */
public final class WritePipeline {

    private final SchemaRegistry registry;

    public WritePipeline(SchemaRegistry registry) {
        this.registry = registry;
    }

    public SchemaRegistry registry() {
        return registry;
    }

    /** Lesesicht für einen Client in Version K: {@code normalize(down(stored, K), K)}. */
    public ObjectNode view(JsonNode stored, int k) {
        return Normalizer.normalize(registry.toVersion(stored, k), registry.version(k).fields());
    }

    /**
     * @param stored   aktueller Stand in vN, {@code null} bei Create
     * @param revision Stand der If-Match-Revision in vN, {@code null} wenn keine (dann ist die Basis {@code stored})
     * @param written  Client-Dokument in vK
     * @param k        Schema-Version des Clients
     */
    public WriteResult write(JsonNode stored, JsonNode revision, JsonNode written, int k, ConflictPolicy policy) {
        SchemaVersion vk = registry.version(k);
        SchemaVersion vn = registry.latest();
        int n = vn.number();
        boolean create = stored == null;
        if (written == null || !written.isObject()) {
            throw UnprocessableException.validation("", "Body muss ein JSON-Objekt sein");
        }

        ObjectNode current = create ? Json.object() : (ObjectNode) stored;
        JsonNode rev = create ? Json.object() : (revision != null ? revision : stored);

        // base' und w' in vK
        ObjectNode base = Normalizer.normalize(create ? Json.object() : registry.toVersion(rev, k), vk.fields());
        List<Violation> violations = new ArrayList<>();
        ObjectNode w = Normalizer.normalizeWrite(written, base, vk.fields(), violations);
        if (violations.isEmpty()) {
            violations.addAll(Validator.validateView(w, vk.fields()));
        }
        if (create) {
            violations.addAll(notCreatableFrom(k, vn));
        }
        if (!violations.isEmpty()) {
            throw new UnprocessableException(Kind.VALIDATION, violations);
        }

        // nach vN heben und diffen
        ObjectNode upBase = registry.toLatest(base, k);
        ObjectNode upW = registry.toLatest(w, k);
        List<Op> delta = JsonDiff.diff(upBase, upW);
        // Ein leerer Diff in vN heißt nur dann „nichts geändert“, wenn auch der Client nichts geändert hat. Sonst ist die
        // Änderung beim up verlorengegangen, und der Fidelity-Check unten muss sie melden.
        if (delta.isEmpty() && !create && JsonDiff.diff(base, w).isEmpty()) {
            return new WriteResult(current, true, delta, List.of());
        }

        // anwenden
        ObjectNode storedEffective = Normalizer.normalize(current, vn.fields());
        ObjectNode baseEffective = Normalizer.normalize(rev, vn.fields());
        DeltaApplier.Outcome outcome = DeltaApplier.apply(delta, current, storedEffective, baseEffective, policy,
                path -> registry.overwriteFrom(path, k) == Overwrite.ALLOWED);
        if (!outcome.conflicts().isEmpty()) {
            throw new ConflictException(outcome.conflicts());
        }
        if (!outcome.lossy().isEmpty()) {
            throw new UnprocessableException(Kind.FIDELITY,
                    lossyViolations(outcome.lossy(), base, w, baseEffective, k, n));
        }
        ObjectNode result = outcome.result();
        materializeDefaults(result, vn);

        // Fidelity
        ObjectNode echo = view(result, k);
        ObjectNode storedView = create ? null : view(current, k);
        List<Violation> fidelity = FidelityCheck.check(base, w, echo, storedView, outcome.storedWon(), n);
        if (!fidelity.isEmpty()) {
            throw new UnprocessableException(Kind.FIDELITY, fidelity);
        }

        // Validierung in vN, Pfade nach vK zurückgemappt. Ein Pflichtfeld mit Default gilt als vorhanden, auch wenn
        // der Default nicht gespeichert wird.
        List<Violation> invalid = Validator.validate(Normalizer.normalize(result, vn.fields()), vn.fields()).stream()
                .map(v -> toClient(v, k, n))
                .toList();
        if (!invalid.isEmpty()) {
            throw new UnprocessableException(Kind.VALIDATION, invalid);
        }

        boolean noOp = !create && Json.same(result, current);
        return new WriteResult(noOp ? current : result, noOp, delta, outcome.resolved());
    }

    private static List<Violation> notCreatableFrom(int k, SchemaVersion vn) {
        return vn.fields().stream()
                .filter(f -> f.since() > k && !f.creatableFromOlder())
                .map(f -> new Violation(f.name() + " (in v" + k + " nicht sichtbar)",
                        "Objekte können erst ab v" + f.since() + " angelegt werden (Pflichtfeld ohne Default)"))
                .toList();
    }

    static void materializeDefaults(ObjectNode result, SchemaVersion vn) {
        for (FieldDeclaration f : vn.fields()) {
            if (f.materializeDefault() && !result.has(f.name()) && f.defaultSpec() instanceof DefaultSpec.Static s) {
                result.set(f.name(), s.value());
            }
        }
    }

    private Violation toClient(Violation v, int k, int n) {
        if (k == n) {
            return v;
        }
        List<String> paths = registry.clientPaths(DocPath.parse(v.path()), k);
        return new Violation(String.join(", ", paths), v.message() + " (in v" + n + ": " + v.path() + ")");
    }

    /**
     * Für Ops, deren Basis die Lens nicht verlustfrei durch vK transportiert hat: Fehler an den vK-Pfaden, die
     * der Client tatsächlich geändert hat (z.B. {@code port}), nicht an {@code url}.
     */
    private List<Violation> lossyViolations(List<Op> lossy, JsonNode base, JsonNode w, JsonNode baseEffective,
                                            int k, int n) {
        Set<DocPath> changed = JsonDiff.paths(JsonDiff.diff(base, w));
        List<Violation> out = new ArrayList<>();
        for (Op op : lossy) {
            List<String> mapped = registry.clientPaths(op.path(), k);
            List<String> hit = changed.stream()
                    .filter(c -> mapped.contains(c.topLevelField()) || mapped.contains(c.toString()))
                    .map(DocPath::toString)
                    .toList();
            String stored = Json.render(op.path().get(baseEffective));
            String reason = registry.overwriteFrom(op.path(), k) == Overwrite.FORBIDDEN_BY_SCHEMA
                    ? " ist aus v" + k + " nicht erlaubt: gespeichert ist " + stored + ", ein Wert, den v" + k
                            + " nicht kennt, und " + op.path() + " ist mit enumOverwritableFromOlder: false deklariert"
                    : " ist in v" + n + " nicht darstellbar: " + op.path()
                            + " enthält Information, die in v" + k
                            + " nicht sichtbar ist und verloren ginge (gespeichert: " + stored + ", aus v" + k
                            + " rekonstruiert: " + Json.render(op.from()) + ")";
            for (String p : hit.isEmpty() ? mapped : hit) {
                out.add(new Violation(p, "Änderung an " + p + reason));
            }
        }
        return out;
    }
}

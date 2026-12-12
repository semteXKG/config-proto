package com.example.configproto.api;

import com.example.configproto.api.SchemaCatalog.Snapshot;
import com.example.configproto.engine.Conflict;
import com.example.configproto.engine.ConflictPolicy;
import com.example.configproto.engine.MergePatch;
import com.example.configproto.engine.SchemaUpgrade;
import com.example.configproto.engine.UnprocessableException;
import com.example.configproto.engine.UnprocessableException.Kind;
import com.example.configproto.engine.VersionLifecycle;
import com.example.configproto.engine.Violation;
import com.example.configproto.engine.WritePipeline;
import com.example.configproto.engine.WriteResult;
import com.example.configproto.store.ConfigNotFoundException;
import com.example.configproto.store.InMemoryConfigStore;
import com.example.configproto.store.InMemoryConfigStore.Created;
import com.example.configproto.store.InMemoryConfigStore.Revision;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Orchestriert Store und Engine. Lesen und Schreiben einer Config laufen unter einem Lock, damit zwischen
 * „stored lesen“ und „neue Revision speichern“ niemand dazwischenschreibt (Prototyp: ein globaler Lock).
 */
@Service
public class ConfigService {

    public record Result(String id, long revision, int version, JsonNode body, boolean noOp,
                         ConflictPolicy policy, List<Conflict> resolvedConflicts) {
    }

    private static final Logger log = LoggerFactory.getLogger(ConfigService.class);

    private final InMemoryConfigStore store;
    private final SchemaCatalog schemas;
    private final ConflictPolicy policy;

    public ConfigService(InMemoryConfigStore store, SchemaCatalog schemas, ConfigProperties properties) {
        this.store = store;
        this.schemas = schemas;
        this.policy = properties.conflictPolicy();
    }

    public synchronized Result read(String id, int k) {
        lifecycle().checkReadable(k);
        Revision current = current(id);
        return result(id, current, k, false, List.of());
    }

    public synchronized Result create(JsonNode body, int k) {
        lifecycle().checkWritable(k);
        WriteResult written = pipeline().write(null, null, body, k, policy);
        Created created = store.create(written.document(), k);
        return result(created.id(), created.revision(), k, false, List.of());
    }

    public synchronized Result replace(String id, JsonNode body, int k, String ifMatch) {
        lifecycle().checkWritable(k);
        Revision current = current(id);
        Revision base = resolveIfMatch(id, ifMatch, current);
        return write(id, current, base, body, k);
    }

    public synchronized Result patch(String id, JsonNode patch, int k, String ifMatch) {
        lifecycle().checkWritable(k);
        Revision current = current(id);
        Revision base = resolveIfMatch(id, ifMatch, current);
        JsonNode body = MergePatch.applyMarkingDeletes(pipeline().view(base.document(), k), patch);
        return write(id, current, base, body, k);
    }

    /**
     * Nimmt eine neue neueste Version auf und hebt alle gespeicherten Dokumente hinein. Ginge dabei an einem aktuellen
     * Stand etwas verloren, bleibt alles, wie es war (422). Die Historie kommt mit, damit alte ETags gültig bleiben.
     * Alte Revisionen, die sich nicht umwandeln lassen, fallen heraus; If-Match darauf ergibt dann wie üblich 412.
     *
     * @return Nummer der neuen Version
     */
    public synchronized int addSchema(ObjectNode definition) {
        WritePipeline from = pipeline();
        Snapshot next = schemas.with(definition);

        List<Violation> problems = new ArrayList<>();
        for (String id : store.ids()) {
            List<Violation> found = new ArrayList<>();
            SchemaUpgrade.lift(from, next.pipeline(), current(id).document(), found);
            found.forEach(v -> problems.add(new Violation(id + ", " + v.path(), v.message())));
        }
        if (!problems.isEmpty()) {
            throw new UnprocessableException(Kind.VALIDATION, problems);
        }

        schemas.save(next);
        List<String> shortened = store.transformAll(document -> {
            List<Violation> found = new ArrayList<>();
            ObjectNode lifted = SchemaUpgrade.lift(from, next.pipeline(), document, found);
            return found.isEmpty() ? Optional.of(lifted) : Optional.empty();
        });
        schemas.activate(next);
        if (!shortened.isEmpty()) {
            log.warn("v{}: Historie gekürzt, weil alte Revisionen nicht umwandelbar sind: {}",
                    next.registry().latestVersion(), shortened);
        }
        return next.registry().latestVersion();
    }

    /** Liest Schemas und Store in einem zusammenpassenden Stand, ohne dass {@link #addSchema} dazwischenkommt. */
    synchronized <T> T consistently(Supplier<T> read) {
        return read.get();
    }

    private WritePipeline pipeline() {
        return schemas.current().pipeline();
    }

    private VersionLifecycle lifecycle() {
        return schemas.current().lifecycle();
    }

    private Result write(String id, Revision current, Revision base, JsonNode body, int k) {
        JsonNode revision = base.number() == current.number() ? null : base.document();
        WriteResult written = pipeline().write(current.document(), revision, body, k, policy);
        if (written.noOp()) {
            return result(id, current, k, true, written.resolvedConflicts());
        }
        Revision saved = store.append(id, current.number(), written.document(), k);
        return result(id, saved, k, false, written.resolvedConflicts());
    }

    private Result result(String id, Revision revision, int k, boolean noOp, List<Conflict> resolved) {
        return new Result(id, revision.number(), k, pipeline().view(revision.document(), k), noOp, policy, resolved);
    }

    private Revision current(String id) {
        return store.current(id).orElseThrow(() -> new ConfigNotFoundException(id));
    }

    private Revision resolveIfMatch(String id, String ifMatch, Revision current) {
        if (ifMatch == null || ifMatch.isBlank() || ifMatch.trim().equals("*")) {
            return current;
        }
        String tag = ifMatch.trim();
        if (tag.startsWith("W/")) {
            tag = tag.substring(2);
        }
        tag = tag.replace("\"", "");
        long number;
        try {
            number = Long.parseLong(tag);
        } catch (NumberFormatException e) {
            throw new PreconditionFailedException("If-Match " + ifMatch + " ist keine Revision dieser Config");
        }
        return store.revision(id, number).orElseThrow(() -> new PreconditionFailedException(
                "Revision " + number + " von " + id + " existiert nicht (mehr) in der Historie"));
    }
}

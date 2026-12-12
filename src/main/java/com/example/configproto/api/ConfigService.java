package com.example.configproto.api;

import com.example.configproto.engine.Conflict;
import com.example.configproto.engine.ConflictPolicy;
import com.example.configproto.engine.MergePatch;
import com.example.configproto.engine.VersionLifecycle;
import com.example.configproto.engine.WritePipeline;
import com.example.configproto.engine.WriteResult;
import com.example.configproto.store.ConfigNotFoundException;
import com.example.configproto.store.InMemoryConfigStore;
import com.example.configproto.store.InMemoryConfigStore.Created;
import com.example.configproto.store.InMemoryConfigStore.Revision;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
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

    private final InMemoryConfigStore store;
    private final WritePipeline pipeline;
    private final VersionLifecycle lifecycle;
    private final ConflictPolicy policy;

    public ConfigService(InMemoryConfigStore store, WritePipeline pipeline, VersionLifecycle lifecycle,
                         ConfigProperties properties) {
        this.store = store;
        this.pipeline = pipeline;
        this.lifecycle = lifecycle;
        this.policy = properties.conflictPolicy();
    }

    public synchronized Result read(String id, int k) {
        lifecycle.checkReadable(k);
        Revision current = current(id);
        return result(id, current, k, false, List.of());
    }

    public synchronized Result create(JsonNode body, int k) {
        lifecycle.checkWritable(k);
        WriteResult written = pipeline.write(null, null, body, k, policy);
        Created created = store.create(written.document(), k);
        return result(created.id(), created.revision(), k, false, List.of());
    }

    public synchronized Result replace(String id, JsonNode body, int k, String ifMatch) {
        lifecycle.checkWritable(k);
        Revision current = current(id);
        Revision base = resolveIfMatch(id, ifMatch, current);
        return write(id, current, base, body, k);
    }

    public synchronized Result patch(String id, JsonNode patch, int k, String ifMatch) {
        lifecycle.checkWritable(k);
        Revision current = current(id);
        Revision base = resolveIfMatch(id, ifMatch, current);
        JsonNode body = MergePatch.applyMarkingDeletes(pipeline.view(base.document(), k), patch);
        return write(id, current, base, body, k);
    }

    private Result write(String id, Revision current, Revision base, JsonNode body, int k) {
        JsonNode revision = base.number() == current.number() ? null : base.document();
        WriteResult written = pipeline.write(current.document(), revision, body, k, policy);
        if (written.noOp()) {
            return result(id, current, k, true, written.resolvedConflicts());
        }
        Revision saved = store.append(id, current.number(), written.document(), k);
        return result(id, saved, k, false, written.resolvedConflicts());
    }

    private Result result(String id, Revision revision, int k, boolean noOp, List<Conflict> resolved) {
        return new Result(id, revision.number(), k, pipeline.view(revision.document(), k), noOp, policy, resolved);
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

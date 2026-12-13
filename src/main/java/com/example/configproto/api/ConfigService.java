package com.example.configproto.api;

import com.example.configproto.api.SchemaCatalog.Schema;
import com.example.configproto.engine.Conflict;
import com.example.configproto.engine.ConflictPolicy;
import com.example.configproto.engine.MergePatch;
import com.example.configproto.engine.SchemaPreview;
import com.example.configproto.engine.SchemaUpgrade;
import com.example.configproto.engine.SchemaVersion;
import com.example.configproto.engine.UnprocessableException;
import com.example.configproto.engine.UnprocessableException.Kind;
import com.example.configproto.engine.VersionPolicy;
import com.example.configproto.engine.VersionStatus;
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

    /**
     * Was der Client über sich angibt.
     *
     * @param schema  ID des Schemas; beim Anlegen nötig, sonst {@code null} oder das Schema der Config
     * @param version Schema-Version, {@code null} für die neueste
     */
    public record Client(String schema, Integer version) {
    }

    /**
     * @param versionPolicy Status der Version, in der geantwortet wird
     * @param latestVersion neueste Version des Schemas
     */
    public record Result(String id, String schema, int version, VersionPolicy versionPolicy, int latestVersion, long revision,
                         JsonNode body, boolean noOp, ConflictPolicy policy, List<Conflict> resolvedConflicts) {
    }

    /** Schema und Version, in denen ein Aufruf arbeitet. */
    private record Context(Schema schema, int version) {

        static Context of(Schema schema, Client client) {
            return new Context(schema, client.version() == null ? schema.registry().latestVersion() : client.version());
        }

        Context readable() {
            schema.lifecycle().checkReadable(version);
            return this;
        }

        Context writable() {
            schema.lifecycle().checkWritable(version);
            return this;
        }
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

    public synchronized Result read(String id, Client client) {
        Context context = contextOf(id, client).readable();
        return result(id, current(id), context, false, List.of());
    }

    public synchronized Result create(JsonNode body, Client client) {
        Context context = Context.of(schemaForNewConfig(client), client).writable();
        Schema schema = context.schema();
        WriteResult written = schema.pipeline().write(null, null, body, context.version(), policy);
        Created created = store.create(schema.id(), written.document(), context.version());
        return result(created.id(), created.revision(), context, false, List.of());
    }

    public synchronized Result replace(String id, JsonNode body, Client client, String ifMatch) {
        Context context = contextOf(id, client).writable();
        Revision current = current(id);
        Revision base = resolveIfMatch(id, ifMatch, current);
        return write(id, current, base, body, context);
    }

    public synchronized Result patch(String id, JsonNode patch, Client client, String ifMatch) {
        Context context = contextOf(id, client).writable();
        Revision current = current(id);
        Revision base = resolveIfMatch(id, ifMatch, current);
        JsonNode view = context.schema().pipeline().view(base.document(), context.version());
        return write(id, current, base, MergePatch.applyMarkingDeletes(view, patch), context);
    }

    private Schema schemaForNewConfig(Client client) {
        if (client.schema() == null) {
            throw new BadRequestException("Beim Anlegen muss der Header " + ConfigController.SCHEMA_HEADER
                    + " das Schema nennen. Vorhanden: " + schemas.ids());
        }
        return schemas.find(client.schema()).orElseThrow(() -> new BadRequestException(
                "Schema '" + client.schema() + "' gibt es nicht. Vorhanden: " + schemas.ids()));
    }

    /** Das Schema ergibt sich aus der Config. Nennt der Client ein anderes, spricht er die falsche Config an. */
    private Context contextOf(String id, Client client) {
        Schema schema = schemaOf(id);
        if (client.schema() != null && !client.schema().equals(schema.id())) {
            throw new BadRequestException("Config " + id + " gehört zu Schema '" + schema.id() + "', nicht zu '"
                    + client.schema() + "'");
        }
        return Context.of(schema, client);
    }

    /** @param id ID eines Schemas oder {@code null} */
    Optional<Schema> findSchema(String id) {
        return Optional.ofNullable(id).map(String::trim).flatMap(schemas::find);
    }

    /** Wie {@link #schemaOf}, aber leer, wenn es die Config nicht gibt. */
    Optional<Schema> findSchemaOf(String configId) {
        return store.schemaOf(configId).flatMap(schemas::find);
    }

    /** Aktueller Stand des Schemas, zu dem die Config gehört. */
    Schema schemaOf(String id) {
        String schema = store.schemaOf(id).orElseThrow(() -> new ConfigNotFoundException(id));
        return schemas.find(schema).orElseThrow(() -> new IllegalStateException("Schema " + schema + " fehlt"));
    }

    /**
     * Nimmt eine neue neueste Version eines Schemas oder ein neues Schema auf und hebt dessen gespeicherte Dokumente
     * hinein; Configs anderer Schemas bleiben unberührt. Ginge dabei an einem aktuellen
     * Stand etwas verloren, bleibt alles, wie es war (422). Die Historie kommt mit, damit alte ETags gültig bleiben.
     * Alte Revisionen, die sich nicht umwandeln lassen, fallen heraus; If-Match darauf ergibt dann wie üblich 412.
     *
     * @return Stand des Schemas mit der neuen Version
     */
    public synchronized Schema addSchema(ObjectNode definition) {
        Schema next = schemas.with(definition);
        Optional<Schema> known = schemas.find(next.id());
        if (known.isEmpty()) {
            schemas.save(next);
            schemas.activate(next);
            return next;
        }
        WritePipeline from = known.get().pipeline();

        List<Violation> problems = new ArrayList<>();
        for (String id : store.ids(next.id())) {
            List<Violation> found = new ArrayList<>();
            SchemaUpgrade.lift(from, next.pipeline(), current(id).document(), found);
            found.forEach(v -> problems.add(new Violation(id + ", " + v.path(), v.message())));
        }
        if (!problems.isEmpty()) {
            throw new UnprocessableException(Kind.VALIDATION, problems);
        }

        schemas.save(next);
        List<String> shortened = store.transformAll(next.id(), document -> {
            List<Violation> found = new ArrayList<>();
            ObjectNode lifted = SchemaUpgrade.lift(from, next.pipeline(), document, found);
            return found.isEmpty() ? Optional.of(lifted) : Optional.empty();
        });
        schemas.activate(next);
        if (!shortened.isEmpty()) {
            log.warn("{} v{}: Historie gekürzt, weil alte Revisionen nicht umwandelbar sind: {}",
                    next.id(), next.registry().latestVersion(), shortened);
        }
        return next;
    }

    /**
     * @param schema  Stand des Schemas, wie er nach dem Hochladen wäre
     * @param configs betroffene Configs, leer bei einem neuen Schema
     */
    record Preview(Schema schema, List<PreviewedConfig> configs) {

        boolean accepted() {
            return configs.stream().allMatch(c -> c.preview().problems().isEmpty());
        }
    }

    /** @param lostRevisions alte Revisionen, die aus der Historie fielen, weil sie sich nicht umwandeln lassen */
    record PreviewedConfig(String id, SchemaPreview preview, List<Long> lostRevisions) {
    }

    /** Zeigt, was {@link #addSchema} täte. Ändert nichts. Ungültige Definitionen ergeben dieselben Fehler wie dort. */
    synchronized Preview previewSchema(ObjectNode definition) {
        Schema next = schemas.with(definition);
        Optional<Schema> known = schemas.find(next.id());
        if (known.isEmpty()) {
            return new Preview(next, List.of());
        }
        WritePipeline from = known.get().pipeline();
        List<Integer> readable = known.get().registry().versions().stream().map(SchemaVersion::number)
                .filter(k -> next.lifecycle().policy(k).status() != VersionStatus.GONE).toList();
        return new Preview(next, store.ids(next.id()).stream().map(id -> new PreviewedConfig(id,
                SchemaPreview.of(from, next.pipeline(), current(id).document(), readable),
                lostRevisions(store.history(id), from, next.pipeline()))).toList());
    }

    /** Ab der jüngsten alten Revision, die sich nicht umwandeln lässt, fallen alle weg, siehe {@code transformAll}. */
    private static List<Long> lostRevisions(List<Revision> history, WritePipeline from, WritePipeline to) {
        for (int i = history.size() - 2; i >= 0; i--) {
            List<Violation> found = new ArrayList<>();
            SchemaUpgrade.lift(from, to, history.get(i).document(), found);
            if (!found.isEmpty()) {
                return history.subList(0, i + 1).stream().map(Revision::number).toList();
            }
        }
        return List.of();
    }

    /** Liest Schemas und Store in einem zusammenpassenden Stand, ohne dass {@link #addSchema} dazwischenkommt. */
    synchronized <T> T consistently(Supplier<T> read) {
        return read.get();
    }

    private Result write(String id, Revision current, Revision base, JsonNode body, Context context) {
        int k = context.version();
        JsonNode revision = base.number() == current.number() ? null : base.document();
        WriteResult written = context.schema().pipeline().write(current.document(), revision, body, k, policy);
        if (written.noOp()) {
            return result(id, current, context, true, written.resolvedConflicts());
        }
        Revision saved = store.append(id, current.number(), written.document(), k);
        return result(id, saved, context, false, written.resolvedConflicts());
    }

    private Result result(String id, Revision revision, Context context, boolean noOp, List<Conflict> resolved) {
        Schema schema = context.schema();
        int k = context.version();
        return new Result(id, schema.id(), k, schema.lifecycle().policy(k),
                schema.registry().latestVersion(), revision.number(),
                schema.pipeline().view(revision.document(), k), noOp, policy, resolved);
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

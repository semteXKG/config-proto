package com.example.configproto.api;

import com.example.configproto.api.SchemaCatalog.Schema;
import com.example.configproto.engine.DefaultSpec;
import com.example.configproto.engine.DocPath;
import com.example.configproto.engine.FieldDeclaration;
import com.example.configproto.engine.FieldType;
import com.example.configproto.engine.Json;
import com.example.configproto.engine.JsonDiff;
import com.example.configproto.engine.MigrationException;
import com.example.configproto.engine.MigrationSteps;
import com.example.configproto.engine.Op;
import com.example.configproto.engine.SchemaRegistry;
import com.example.configproto.engine.SchemaVersion;
import com.example.configproto.engine.VersionPolicy;
import com.example.configproto.engine.WritePipeline;
import com.example.configproto.store.ConfigNotFoundException;
import com.example.configproto.store.InMemoryConfigStore;
import com.example.configproto.store.InMemoryConfigStore.Revision;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Daten für den Datenbrowser (Seite unter {@code /}): Schemas mit allen Deklarationen, Configs mit Historie. Nur
 * lesend und kein Teil der Client-API aus SPEC.md; geschrieben wird auch aus dem Browser über {@code /configs}.
 * Zeigt bewusst auch Versionen im Status GONE.
 */
@RestController
@RequestMapping("/browser")
public class BrowserController {

    private final SchemaCatalog schemas;
    private final InMemoryConfigStore store;
    private final ConfigService service;

    public BrowserController(SchemaCatalog schemas, InMemoryConfigStore store, ConfigService service) {
        this.schemas = schemas;
        this.store = store;
        this.service = service;
    }

    @GetMapping("/schemas")
    ArrayNode schemas() {
        ArrayNode out = Json.array();
        schemas.all().forEach(schema -> out.add(describe(schema)));
        return out;
    }

    private static ObjectNode describe(Schema schema) {
        SchemaRegistry registry = schema.registry();
        ObjectNode out = Json.object().put("id", schema.id());
        ArrayNode versions = out.putArray("versions");
        for (SchemaVersion v : registry.versions()) {
            VersionPolicy policy = schema.lifecycle().policy(v.number());
            ObjectNode entry = versions.addObject()
                    .put("version", v.number())
                    .put("major", v.major())
                    .put("latest", v.number() == registry.latestVersion())
                    .put("status", policy.status().name());
            SchemaController.putDates(entry, policy);
            ArrayNode fields = entry.putArray("fields");
            v.fields().forEach(f -> fields.add(describe(f, v.number(), registry)));
        }
        return out;
    }

    @GetMapping("/configs")
    ArrayNode configs() {
        ArrayNode out = Json.array();
        for (String id : store.ids()) {
            store.current(id).ifPresent(r -> out.addObject()
                    .put("id", id)
                    .put("schema", store.schemaOf(id).orElseThrow())
                    .put("revision", r.number())
                    .set("name", r.document().path("name")));
        }
        return out;
    }

    @GetMapping("/configs/{id}")
    ObjectNode config(@PathVariable String id) {
        return service.consistently(() -> describeConfig(id));
    }

    private ObjectNode describeConfig(String id) {
        List<Revision> history = store.history(id);
        if (history.isEmpty()) {
            throw new ConfigNotFoundException(id);
        }
        Schema schema = service.schemaOf(id);
        ObjectNode out = Json.object().put("id", id).put("schema", schema.id());
        ArrayNode revisions = out.putArray("revisions");
        for (int i = history.size() - 1; i >= 0; i--) {
            revisions.add(describe(history.get(i), i > 0 ? history.get(i - 1) : null, schema.pipeline()));
        }
        return out;
    }

    /** @param previous Vorgänger, {@code null} bei der ersten oder ältesten noch vorgehaltenen Revision */
    private static ObjectNode describe(Revision revision, Revision previous, WritePipeline pipeline) {
        JsonNode stored = revision.document();
        ObjectNode out = Json.object()
                .put("number", revision.number())
                .put("writtenBy", revision.writtenBy())
                .put("writtenAt", revision.writtenAt().toString());
        out.set("stored", stored);
        if (previous != null) {
            putChanges(out, JsonDiff.diff(previous.document(), stored));
        }
        ArrayNode views = out.putArray("views");
        pipeline.registry().versions().forEach(v -> views.add(view(stored, v, pipeline)));
        return out;
    }

    static void putChanges(ObjectNode out, List<Op> ops) {
        ArrayNode changes = out.putArray("changes");
        for (Op op : ops) {
            ObjectNode change = changes.addObject().put("path", op.path().toString());
            setIfPresent(change, "from", op.from());
            setIfPresent(change, "to", op.to());
        }
    }

    /** Scheitert eine Umrechnung, betrifft das nur diese Version; die anderen bleiben sichtbar. */
    private static ObjectNode view(JsonNode stored, SchemaVersion version, WritePipeline pipeline) {
        try {
            return convertedView(stored, version, pipeline);
        } catch (MigrationException e) {
            ObjectNode out = Json.object().put("version", version.number()).put("error", e.getMessage());
            out.putObject("document");
            out.putArray("defaults");
            out.putArray("incomplete");
            return out;
        }
    }

    private static ObjectNode convertedView(JsonNode stored, SchemaVersion version, WritePipeline pipeline) {
        SchemaRegistry registry = pipeline.registry();
        int k = version.number();
        ObjectNode raw = registry.toVersion(stored, k);
        ObjectNode document = pipeline.view(stored, k);
        ObjectNode out = Json.object().put("version", k);
        out.set("document", document);

        ArrayNode defaults = out.putArray("defaults");
        document.fieldNames().forEachRemaining(name -> {
            if (!raw.has(name)) {
                defaults.add(name);
            }
        });

        // Felder, die vK zwar sieht, aus denen sich der gespeicherte Wert aber nicht wiederherstellen lässt
        ArrayNode incomplete = out.putArray("incomplete");
        ObjectNode roundTrip = registry.toLatest(raw, k);
        for (FieldDeclaration f : registry.latest().fields()) {
            if (!Json.same(roundTrip.get(f.name()), stored.get(f.name()))) {
                registry.clientPaths(DocPath.ROOT.field(f.name()), k).stream()
                        .filter(version::has)
                        .forEach(incomplete::add);
            }
        }
        return out;
    }

    private static ObjectNode describe(FieldDeclaration f, int version, SchemaRegistry registry) {
        ObjectNode out = describeNested(f)
                .put("since", f.since())
                .put("down", f.down().kind().name())
                .put("downRule", f.down().rule())
                .put("creatableFromOlder", f.creatableFromOlder())
                .put("enumOverwritableFromOlder", f.enumOverwritableFromOlder())
                .put("ownMigration", registry.needsOwnMigration(f.name(), version));
        if (f.defaultSpec() instanceof DefaultSpec.Static s) {
            out.set("default", s.value());
        } else if (f.defaultSpec() instanceof DefaultSpec.Derived d) {
            out.put("derived", d.rule());
        }
        if (f.down().pattern() != null) {
            out.put("downPattern", f.down().pattern());
        }
        ArrayNode unknown = out.putArray("unknownToOlder");
        registry.unknownToOlder(f.name(), version).forEach(unknown::add);
        ArrayNode replaces = out.putArray("replaces");
        f.replaces().forEach(replaces::add);
        MigrationSteps steps = registry.stepsFor(f.name(), version);
        ArrayNode up = out.putArray("migrationUp");
        steps.up().forEach(s -> up.add(s.describe()));
        ArrayNode down = out.putArray("migrationDown");
        steps.down().forEach(s -> down.add(s.describe()));
        putMapping(out, "enumDownMapping", f.enumDownMapping());
        putMapping(out, "enumUpMapping", f.enumUpMapping());
        return out;
    }

    private static ObjectNode describeNested(FieldDeclaration f) {
        ObjectNode out = Json.object().put("name", f.name()).put("required", f.required());
        out.set("type", describe(f.type()));
        return out;
    }

    private static ObjectNode describe(FieldType type) {
        ObjectNode out = Json.object();
        switch (type) {
            case FieldType.StringType s -> out.put("kind", "string");
            case FieldType.IntType i -> out.put("kind", "int");
            case FieldType.EnumType e -> {
                ArrayNode values = out.put("kind", "enum").putArray("values");
                e.values().forEach(values::add);
            }
            case FieldType.ObjectType o -> {
                ArrayNode fields = out.put("kind", "object").putArray("fields");
                o.fields().forEach(f -> fields.add(describeNested(f)));
            }
            case FieldType.ArrayType a -> out.put("kind", "array").set("element", describe(a.element()));
        }
        return out;
    }

    private static void putMapping(ObjectNode out, String name, Map<String, String> mapping) {
        if (!mapping.isEmpty()) {
            ObjectNode node = out.putObject(name);
            mapping.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(e -> node.put(e.getKey(), e.getValue()));
        }
    }

    private static void setIfPresent(ObjectNode out, String name, JsonNode value) {
        if (!Json.isAbsent(value)) {
            out.set(name, value);
        }
    }
}

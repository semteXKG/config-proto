package com.example.configproto.api;

import com.example.configproto.engine.Migration;
import com.example.configproto.engine.SchemaDefinitionException;
import com.example.configproto.engine.SchemaRegistry;
import com.example.configproto.engine.UnknownVersionException;
import com.example.configproto.engine.VersionLifecycle;
import com.example.configproto.engine.VersionPolicy;
import com.example.configproto.engine.WritePipeline;
import com.example.configproto.schema.SchemaDirectory;
import com.example.configproto.schema.SchemaJson;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

/**
 * Die gerade gültigen Schemas, jedes unter seiner ID und mit eigener Versionsreihe. Geladen wird beim Start aus
 * {@code config.schema-dir}; ungültige Schemas verhindern den Start. Zur Laufzeit kommen Schemas und Versionen über
 * {@link ConfigService#addSchema} dazu.
 */
@Component
public class SchemaCatalog {

    /** Zusammengehöriger, unveränderlicher Stand eines Schemas. Wer mehrere Teile braucht, holt ihn einmal. */
    public record Schema(String id, List<ObjectNode> definitions, SchemaRegistry registry, WritePipeline pipeline,
                         VersionLifecycle lifecycle) {

        public Optional<ObjectNode> definition(int version) {
            return definitions.stream().filter(d -> SchemaJson.versionOf(d) == version).findFirst();
        }
    }

    private final SchemaDirectory directory;
    private final List<SchemaMigration> migrations;
    private final Map<String, ConfigProperties.SchemaSettings> settings;
    private final Clock clock;
    /** Wird nie verändert, nur ersetzt. */
    private volatile SortedMap<String, Schema> schemas;

    /** @param migrations eigene Migrationen (Beans) für Schritte, die das JSON-Format nicht ausdrücken kann */
    public SchemaCatalog(ConfigProperties properties, List<SchemaMigration> migrations, Clock clock) {
        this.directory = new SchemaDirectory(Path.of(properties.schemaDir()));
        this.migrations = List.copyOf(migrations);
        this.settings = properties.schemas();
        this.clock = clock;
        this.schemas = loadAll();
    }

    private SortedMap<String, Schema> loadAll() {
        SortedMap<String, List<ObjectNode>> definitions = directory.load();
        SortedMap<String, Schema> loaded = new TreeMap<>();
        List<String> errors = new ArrayList<>();
        definitions.forEach((id, versions) -> {
            try {
                loaded.put(id, schema(id, versions));
            } catch (SchemaDefinitionException e) {
                e.errors().forEach(error -> errors.add(id + ": " + error));
            } catch (UnknownVersionException | IllegalArgumentException e) {
                errors.add("config.schemas." + id + ": " + e.getMessage());
            }
        });
        // Ohne Schema blieben beide wirkungslos, z.B. nach einem Tippfehler in der ID.
        settings.keySet().stream().filter(id -> !definitions.containsKey(id))
                .forEach(id -> errors.add("config.schemas." + id + ": dieses Schema gibt es nicht"));
        migrations.stream().map(SchemaMigration::schema).filter(id -> !definitions.containsKey(id))
                .forEach(id -> errors.add("Migration für " + id + ": dieses Schema gibt es nicht"));
        if (!errors.isEmpty()) {
            throw new SchemaDefinitionException(errors);
        }
        return loaded;
    }

    /** Alle Schemas, nach ID sortiert. */
    public List<Schema> all() {
        return List.copyOf(schemas.values());
    }

    public Optional<Schema> find(String id) {
        return Optional.ofNullable(schemas.get(id));
    }

    /** Geprüfter Stand eines Schemas mit einer Version mehr, bei neuer ID mit der ersten. Ändert noch nichts. */
    Schema with(ObjectNode uploaded) {
        ObjectNode definition = SchemaJson.forUpload(uploaded, clock.instant());
        String id = SchemaJson.idOf(definition);
        int version = SchemaJson.versionOf(definition);
        Schema known = schemas.get(id);
        if (known == null) {
            if (version != 1) {
                throw new SchemaDefinitionException(List.of("Schema '" + id + "' gibt es noch nicht, ein neues beginnt "
                        + "mit version 1. Vorhanden: " + ids()));
            }
            return schema(id, List.of(definition));
        }
        int latest = known.registry().latestVersion();
        if (version <= latest) {
            throw new SchemaExistsException("v" + version + " von Schema '" + id + "' gibt es schon, und Versionen sind "
                    + "unveränderlich. Die nächste ist v" + (latest + 1));
        }
        List<ObjectNode> definitions = new ArrayList<>(known.definitions());
        definitions.add(definition);
        return schema(id, definitions);
    }

    /** Legt die neueste Version von {@code next} als Datei ab. Erst danach darf {@link #activate} folgen. */
    void save(Schema next) {
        int version = next.registry().latestVersion();
        try {
            directory.save(next.definition(version).orElseThrow());
        } catch (FileAlreadyExistsException e) {
            throw new SchemaExistsException(next.id() + "/v" + version + ".json liegt schon im Schema-Ordner, ist aber "
                    + "noch nicht geladen. Sie gilt nach einem Neustart");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void activate(Schema next) {
        SortedMap<String, Schema> replaced = new TreeMap<>(schemas);
        replaced.put(next.id(), next);
        schemas = replaced;
    }

    /** Vorhandene IDs für Fehlermeldungen. */
    String ids() {
        SortedMap<String, Schema> current = schemas;
        return current.isEmpty() ? "keine" : String.join(", ", current.keySet());
    }

    private Schema schema(String id, List<ObjectNode> definitions) {
        List<Migration> own = migrations.stream().filter(m -> m.schema().equals(id))
                .map(SchemaMigration::migration).toList();
        SchemaRegistry registry = new SchemaRegistry(SchemaJson.toVersions(definitions), own);
        Map<Integer, VersionPolicy> policies = policies(id);
        VersionLifecycle lifecycle = new VersionLifecycle(registry, policies, clock);
        policies.forEach((version, policy) -> {
            // Das Datum darf auch aus retire stammen, z.B. wenn hier nur sunset verschoben wird.
            if (policy.needsAnnouncement() && lifecycle.policy(version).deprecation() == null) {
                throw new IllegalArgumentException("v" + version + " braucht deprecation, sonst erfahren Clients nicht, "
                        + "seit wann die Version veraltet ist");
            }
        });
        return new Schema(id, List.copyOf(definitions), registry, new WritePipeline(registry), lifecycle);
    }

    private Map<Integer, VersionPolicy> policies(String id) {
        Map<Integer, VersionPolicy> policies = new HashMap<>();
        if (settings.containsKey(id)) {
            settings.get(id).versions().forEach((version, s) -> policies.put(version, new VersionPolicy(s.status(),
                    instant(s.deprecation()), instant(s.readOnlyFrom()), instant(s.sunset()))));
        }
        policies.forEach((version, policy) -> {
            if (!policy.isInOrder()) {
                throw new IllegalArgumentException("v" + version
                        + ": die Reihenfolge muss deprecation, read-only-from, sunset sein");
            }
        });
        return policies;
    }

    private static Instant instant(String value) {
        try {
            return value == null || value.isBlank() ? null : Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Zeitpunkt wie 2027-05-01T00:00:00Z erwartet, war " + value, e);
        }
    }
}

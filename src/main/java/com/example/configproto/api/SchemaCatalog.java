package com.example.configproto.api;

import com.example.configproto.engine.Migration;
import com.example.configproto.engine.SchemaRegistry;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Die gerade gültigen Schemas. Geladen wird beim Start aus {@code config.schema-dir}; ungültige Schemas verhindern
 * den Start. Zur Laufzeit kommen Versionen über {@link ConfigService#addSchema} dazu.
 */
@Component
public class SchemaCatalog {

    /** Zusammengehöriger, unveränderlicher Stand. Wer mehrere Teile braucht, holt ihn einmal. */
    public record Snapshot(List<ObjectNode> definitions, SchemaRegistry registry, WritePipeline pipeline,
                           VersionLifecycle lifecycle) {

        public Optional<ObjectNode> definition(int version) {
            return definitions.stream().filter(d -> SchemaJson.versionOf(d) == version).findFirst();
        }
    }

    private final SchemaDirectory directory;
    private final List<Migration> migrations;
    private final Map<Integer, VersionPolicy> policies = new HashMap<>();
    private volatile Snapshot current;

    /** @param migrations eigene Migrationen (Beans) für Schritte, die das JSON-Format nicht ausdrücken kann */
    public SchemaCatalog(ConfigProperties properties, ObjectProvider<Migration> migrations) {
        this.directory = new SchemaDirectory(Path.of(properties.schemaDir()));
        this.migrations = migrations.stream().toList();
        properties.versions().forEach((version, s) ->
                policies.put(version, new VersionPolicy(s.status(), instant(s.deprecation()), instant(s.sunset()))));
        this.current = snapshot(directory.load());
    }

    public Snapshot current() {
        return current;
    }

    /** Geprüfter Stand mit einer Version mehr. Ändert noch nichts. */
    Snapshot with(ObjectNode definition) {
        int version = SchemaJson.versionOf(definition);
        if (version <= current.registry().latestVersion()) {
            throw new SchemaExistsException("v" + version + " gibt es schon, und Versionen sind unveränderlich. "
                    + "Die nächste ist v" + (current.registry().latestVersion() + 1));
        }
        List<ObjectNode> definitions = new ArrayList<>(current.definitions());
        definitions.add(definition);
        return snapshot(definitions);
    }

    /** Legt die neueste Version von {@code next} als Datei ab. Erst danach darf {@link #activate} folgen. */
    void save(Snapshot next) {
        int version = next.registry().latestVersion();
        try {
            directory.save(version, next.definition(version).orElseThrow());
        } catch (FileAlreadyExistsException e) {
            throw new SchemaExistsException("v" + version + ".json liegt schon im Schema-Ordner, ist aber noch nicht "
                    + "geladen. Sie gilt nach einem Neustart");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void activate(Snapshot next) {
        current = next;
    }

    private Snapshot snapshot(List<ObjectNode> definitions) {
        SchemaRegistry registry = new SchemaRegistry(SchemaJson.toVersions(definitions), migrations);
        return new Snapshot(List.copyOf(definitions), registry, new WritePipeline(registry),
                new VersionLifecycle(registry, policies));
    }

    private static Instant instant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }
}

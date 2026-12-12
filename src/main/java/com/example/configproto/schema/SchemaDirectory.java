package com.example.configproto.schema;

import com.example.configproto.engine.Json;
import com.example.configproto.engine.SchemaDefinitionException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/** Ordner mit einer Datei {@code v<N>.json} je Schema-Version. Andere Dateiendungen werden ignoriert. */
public final class SchemaDirectory {

    private final Path dir;

    public SchemaDirectory(Path dir) {
        this.dir = dir;
    }

    /** @throws SchemaDefinitionException wenn der Ordner fehlt, leer ist oder eine Datei nicht lesbar ist */
    public List<ObjectNode> load() {
        if (!Files.isDirectory(dir)) {
            throw new SchemaDefinitionException(List.of("Schema-Ordner " + dir.toAbsolutePath() + " gibt es nicht"));
        }
        List<Path> files;
        try (Stream<Path> entries = Files.list(dir)) {
            files = entries.filter(f -> f.getFileName().toString().endsWith(".json")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (files.isEmpty()) {
            throw new SchemaDefinitionException(List.of("Im Schema-Ordner " + dir.toAbsolutePath() + " liegt keine v<N>.json"));
        }
        List<ObjectNode> definitions = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (Path file : files) {
            String name = file.getFileName().toString();
            try {
                ObjectNode definition = SchemaJson.parse(Files.readAllBytes(file));
                String expected = fileName(SchemaJson.versionOf(definition));
                if (!name.equals(expected)) {
                    errors.add(name + ": enthält eine Version, die in " + expected + " gehört");
                }
                definitions.add(definition);
            } catch (SchemaDefinitionException e) {
                e.errors().forEach(error -> errors.add(name + ": " + error));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        if (!errors.isEmpty()) {
            throw new SchemaDefinitionException(errors);
        }
        return definitions;
    }

    /**
     * Legt eine neue Version ab, ganz oder gar nicht.
     *
     * @throws FileAlreadyExistsException wenn es die Datei schon gibt; sie bleibt unverändert
     */
    public void save(int version, ObjectNode definition) throws IOException {
        Path target = dir.resolve(fileName(version));
        Path temp = Files.createTempFile(dir, "upload", ".tmp");
        try {
            Files.write(temp, Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(definition));
            Files.move(temp, target);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static String fileName(int version) {
        return "v" + version + ".json";
    }
}

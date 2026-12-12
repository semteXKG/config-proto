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
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Ordner mit einem Unterordner je Schema, benannt nach dessen ID, und darin einer Datei {@code v<N>.json} je Version.
 * Andere Dateiendungen und Ordner, die mit einem Punkt beginnen, werden ignoriert.
 */
public final class SchemaDirectory {

    private final Path dir;

    public SchemaDirectory(Path dir) {
        this.dir = dir;
    }

    /**
     * Definitionen je Schema-ID. Leer, wenn es noch kein Schema gibt.
     *
     * @throws SchemaDefinitionException wenn der Ordner fehlt oder etwas darin nicht lesbar oder falsch abgelegt ist
     */
    public SortedMap<String, List<ObjectNode>> load() {
        if (!Files.isDirectory(dir)) {
            throw new SchemaDefinitionException(List.of("Schema-Ordner " + dir.toAbsolutePath() + " gibt es nicht"));
        }
        SortedMap<String, List<ObjectNode>> schemas = new TreeMap<>();
        List<String> errors = new ArrayList<>();
        for (Path file : jsonFiles(dir)) {
            errors.add(file.getFileName() + ": gehört in den Unterordner seines Schemas, z.B. sensor/" + file.getFileName());
        }
        for (Path folder : folders()) {
            String id = folder.getFileName().toString();
            List<Path> files = jsonFiles(folder);
            if (files.isEmpty()) {
                errors.add(id + ": im Ordner liegt keine v<N>.json");
            }
            List<ObjectNode> definitions = new ArrayList<>();
            files.forEach(file -> read(id, file, definitions, errors));
            schemas.put(id, definitions);
        }
        if (!errors.isEmpty()) {
            throw new SchemaDefinitionException(errors);
        }
        return schemas;
    }

    private static void read(String folder, Path file, List<ObjectNode> definitions, List<String> errors) {
        String name = folder + "/" + file.getFileName();
        try {
            ObjectNode definition = SchemaJson.parse(Files.readAllBytes(file));
            String expected = SchemaJson.idOf(definition) + "/" + fileName(SchemaJson.versionOf(definition));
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

    /**
     * Legt eine neue Version ab, ganz oder gar nicht. Den Ordner eines neuen Schemas legt sie mit an.
     *
     * @throws FileAlreadyExistsException wenn es die Datei schon gibt; sie bleibt unverändert
     */
    public void save(ObjectNode definition) throws IOException {
        // idOf lässt nur Namen zu, die nicht aus dem Schema-Ordner hinausführen.
        Path folder = dir.resolve(SchemaJson.idOf(definition));
        Path target = folder.resolve(fileName(SchemaJson.versionOf(definition)));
        Path temp = Files.createTempFile(dir, "upload", ".tmp");
        boolean isNew = !Files.exists(folder);
        try {
            Files.write(temp, Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(definition));
            Files.createDirectories(folder);
            Files.move(temp, target);
        } catch (IOException e) {
            if (isNew) {
                Files.deleteIfExists(folder); // ein leerer Ordner würde den nächsten Start verhindern
            }
            throw e;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private List<Path> folders() {
        return list(dir).stream()
                .filter(f -> Files.isDirectory(f) && !f.getFileName().toString().startsWith(".")).toList();
    }

    private static List<Path> jsonFiles(Path folder) {
        return list(folder).stream()
                .filter(f -> Files.isRegularFile(f) && f.getFileName().toString().endsWith(".json")).toList();
    }

    private static List<Path> list(Path folder) {
        try (Stream<Path> entries = Files.list(folder)) {
            return entries.sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String fileName(int version) {
        return "v" + version + ".json";
    }
}

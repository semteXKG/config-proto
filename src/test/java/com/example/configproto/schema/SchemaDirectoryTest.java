package com.example.configproto.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

import com.example.configproto.engine.Json;
import com.example.configproto.engine.SchemaDefinitionException;
import com.example.configproto.engine.SchemaRegistry;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SchemaDirectoryTest {

    @TempDir
    Path dir;

    private void assertRejected(String message) {
        assertThatThrownBy(() -> new SchemaDirectory(dir).load())
                .isInstanceOf(SchemaDefinitionException.class).hasMessageContaining(message);
    }

    private void file(String name, String content) throws IOException {
        Path file = dir.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    /** Das sind die Dateien, mit denen die App startet. Schlägt fehl, wenn jemand dort etwas Ungültiges ablegt. */
    @Test
    void theShippedSchemasPassAllChecks() {
        assertThat(new SchemaDirectory(Path.of("schemas")).load()).containsKey("sensor").allSatisfy((id, definitions) ->
                assertThatCode(() -> new SchemaRegistry(SchemaJson.toVersions(definitions), List.of()))
                        .doesNotThrowAnyException());
    }

    @Test
    void savedDefinitionsAreLoadedAgain() throws IOException {
        SchemaDirectory schemas = new SchemaDirectory(dir);
        ObjectNode sensor = (ObjectNode) Json.parse("{\"id\":\"sensor\",\"version\":1,\"fields\":[{\"name\":\"ä\"}]}");
        ObjectNode gateway = (ObjectNode) Json.parse("{\"id\":\"gateway\",\"version\":1,\"fields\":[]}");
        schemas.save(sensor);
        schemas.save(gateway);

        assertThat(schemas.load()).containsExactly(entry("gateway", List.of(gateway)), entry("sensor", List.of(sensor)));
        try (var files = Files.walk(dir)) {
            assertThat(files.filter(Files::isRegularFile)).containsExactlyInAnyOrder(
                    dir.resolve("sensor").resolve("v1.json"), dir.resolve("gateway").resolve("v1.json"));
        }
    }

    @Test
    void anExistingFileIsNeverOverwritten() throws IOException {
        file("sensor/v1.json", "von Hand");

        assertThatThrownBy(() -> new SchemaDirectory(dir).save(
                (ObjectNode) Json.parse("{\"id\":\"sensor\",\"version\":1}"))).isInstanceOf(FileAlreadyExistsException.class);
        assertThat(dir.resolve("sensor/v1.json")).hasContent("von Hand");
    }

    @Test
    void missingDirectoryIsAnErrorButAnEmptyOneIsNot() {
        assertThat(new SchemaDirectory(dir).load()).isEmpty();
        assertThatThrownBy(() -> new SchemaDirectory(dir.resolve("gibtsnicht")).load())
                .isInstanceOf(SchemaDefinitionException.class).hasMessageContaining("gibtsnicht");
    }

    @Test
    void fileNameMustMatchIdAndVersionInside() throws IOException {
        file("sensor/v2.json", "{\"id\":\"sensor\",\"version\":1,\"fields\":[]}");
        file("sensor/v3.json", "{\"id\":\"gateway\",\"version\":3,\"fields\":[]}");
        file("sensor/v4.json", "{\"version\":4,\"fields\":[]}");
        assertRejected("sensor/v1.json gehört");
        assertRejected("gateway/v3.json gehört");
        assertRejected("sensor/v4.json: id");
    }

    /** So lagen die Dateien, als es nur ein Schema gab. */
    @Test
    void filesOutsideASchemaFolderAreNotIgnored() throws IOException {
        file("v1.json", "{\"id\":\"sensor\",\"version\":1,\"fields\":[]}");
        assertRejected("v1.json: gehört in den Unterordner");
    }

    @Test
    void brokenFilesAndEmptyFoldersAreNamed() throws IOException {
        file("sensor/v1.json", "{");
        file("README.md", "wird ignoriert");
        file(".idea/x.json", "wird ignoriert");
        Files.createDirectories(dir.resolve("leer"));
        assertRejected("sensor/v1.json");
        assertRejected("leer: ");
    }
}

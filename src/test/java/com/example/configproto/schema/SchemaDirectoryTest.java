package com.example.configproto.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    /** Das sind die Dateien, mit denen die App startet. Schlägt fehl, wenn jemand dort etwas Ungültiges ablegt. */
    @Test
    void theShippedSchemasPassAllChecks() {
        assertThatCode(() -> new SchemaRegistry(
                SchemaJson.toVersions(new SchemaDirectory(Path.of("schemas")).load()), List.of()))
                .doesNotThrowAnyException();
    }

    @Test
    void savedDefinitionsAreLoadedAgain() throws IOException {
        SchemaDirectory schemas = new SchemaDirectory(dir);
        ObjectNode definition = (ObjectNode) Json.parse("{\"version\":1,\"fields\":[{\"name\":\"ä\"}]}");
        schemas.save(1, definition);

        assertThat(schemas.load()).containsExactly(definition);
        try (var files = Files.list(dir)) {
            assertThat(files).containsExactly(dir.resolve("v1.json"));
        }
    }

    @Test
    void anExistingFileIsNeverOverwritten() throws IOException {
        Files.writeString(dir.resolve("v1.json"), "von Hand");

        assertThatThrownBy(() -> new SchemaDirectory(dir).save(1, Json.object()))
                .isInstanceOf(FileAlreadyExistsException.class);
        assertThat(dir.resolve("v1.json")).hasContent("von Hand");
    }

    @Test
    void missingOrEmptyDirectoryIsAnError() {
        assertRejected(dir.toString());
        assertThatThrownBy(() -> new SchemaDirectory(dir.resolve("gibtsnicht")).load())
                .isInstanceOf(SchemaDefinitionException.class).hasMessageContaining("gibtsnicht");
    }

    @Test
    void fileNameMustMatchTheVersionInside() throws IOException {
        Files.writeString(dir.resolve("v2.json"), "{\"version\":1,\"fields\":[]}");
        assertRejected("v2.json");
    }

    @Test
    void brokenFilesAreNamed() throws IOException {
        Files.writeString(dir.resolve("v1.json"), "{");
        Files.writeString(dir.resolve("README.md"), "wird ignoriert");
        assertRejected("v1.json");
    }
}

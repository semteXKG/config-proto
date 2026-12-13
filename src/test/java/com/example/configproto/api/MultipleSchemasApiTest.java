package com.example.configproto.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.configproto.Fixtures;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Mehrere Schemas nebeneinander: {@code sensor} (v1–v3) und {@code gateway} (v1–v2), jedes mit eigenen Configs. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class MultipleSchemasApiTest {

    private static final String S = ConfigController.SCHEMA_HEADER;
    private static final String V = ConfigController.VERSION_HEADER;

    @TempDir
    static Path root;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ConfigProperties properties;

    @DynamicPropertySource
    static void schemaDir(DynamicPropertyRegistry registry) {
        registry.add("config.schema-dir", () -> {
            try {
                return Fixtures.copySchemas(Files.createTempDirectory(root, "schemas")).toString();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private Path file(String name) {
        return Path.of(properties.schemaDir(), name);
    }

    private ResultActions upload(String json) throws Exception {
        return mvc.perform(post("/schemas").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions create(String schema, String body) throws Exception {
        return mvc.perform(post("/configs").header(S, schema).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String created(String schema, String body) throws Exception {
        return create(schema, body).andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
    }

    @Test
    void everyConfigFollowsItsOwnSchema() throws Exception {
        String sensor = created("sensor", Fixtures.STORED);
        String gateway = created("gateway", "{\"name\":\"Tor\",\"address\":\"a\"}");

        // ohne Versions-Header gilt die neueste Version des jeweiligen Schemas
        mvc.perform(get(sensor)).andExpect(header().string(S, "sensor")).andExpect(header().string(V, "3"));
        mvc.perform(get(gateway)).andExpect(header().string(S, "gateway")).andExpect(header().string(V, "2"))
                .andExpect(jsonPath("$.channel").value(1)).andExpect(jsonPath("$.timeoutMs").doesNotExist());

        // dieselbe Versionsnummer bedeutet je Schema etwas anderes
        mvc.perform(get(sensor).header(V, 1)).andExpect(jsonPath("$.host").value("10.0.4.12"))
                .andExpect(header().exists("Deprecation"));
        mvc.perform(get(gateway).header(V, 1)).andExpect(jsonPath("$.address").value("a"))
                .andExpect(header().doesNotExist("Deprecation"));
        mvc.perform(get(gateway).header(V, 3)).andExpect(status().isBadRequest());
    }

    @Test
    void creatingAConfigNeedsAKnownSchema() throws Exception {
        mvc.perform(post("/configs").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString(S)))
                .andExpect(jsonPath("$.message").value(containsString("sensor")));
        create("gibtsnicht", "{\"name\":\"x\"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("gateway")));
        create("gateway", "{\"name\":\"x\",\"host\":\"h\"}").andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations[0].path").value("host"));
    }

    @Test
    void aClientOfAnotherSchemaIsStopped() throws Exception {
        String gateway = created("gateway", "{\"name\":\"Tor\"}");

        mvc.perform(get(gateway).header(S, "gateway")).andExpect(status().isOk());
        mvc.perform(get(gateway).header(S, "sensor")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("gateway")));
        mvc.perform(patch(gateway).header(S, "sensor").contentType(ConfigController.MERGE_PATCH_JSON)
                .content("{\"name\":\"y\"}")).andExpect(status().isBadRequest());
        mvc.perform(get(gateway)).andExpect(jsonPath("$.name").value("Tor")).andExpect(header().string("ETag", "\"1\""));
    }

    @Test
    void listsSchemasById() throws Exception {
        mvc.perform(get("/schemas")).andExpect(jsonPath("$[*].id", contains("gateway", "sensor")))
                .andExpect(jsonPath("$[0].versions", hasSize(2)));
        mvc.perform(get("/schemas/gateway")).andExpect(jsonPath("$.id").value("gateway"))
                .andExpect(jsonPath("$.versions[1].latest").value(true));
        mvc.perform(get("/schemas/gateway/versions/2")).andExpect(jsonPath("$.id").value("gateway"))
                .andExpect(jsonPath("$.fields[0].name").value("channel"));
        mvc.perform(get("/schemas/gateway/versions/3")).andExpect(status().isNotFound());
        mvc.perform(get("/schemas/gibtsnicht")).andExpect(status().isNotFound());
        mvc.perform(get("/schemas/gibtsnicht/versions/1")).andExpect(status().isNotFound());
    }

    @Test
    void aNewIdCreatesANewSchema() throws Exception {
        String door = """
                {"id":"door","version":1,"fields":[{"name":"locked","type":{"enum":["yes","no"]},"required":true}]}""";
        upload(door).andExpect(status().isCreated())
                .andExpect(header().string("Location", "/schemas/door/versions/1"));
        upload(door).andExpect(status().isConflict());

        assertThat(file("door/v1.json")).content().contains("locked");
        mvc.perform(get(created("door", "{\"locked\":\"yes\"}"))).andExpect(header().string(S, "door"))
                .andExpect(jsonPath("$.locked").value("yes"));
    }

    @Test
    void aNewVersionOnlyTouchesItsOwnSchema() throws Exception {
        String sensor = created("sensor", Fixtures.STORED);
        String gateway = created("gateway", "{\"name\":\"Tor\"}");

        // name entfällt nur bei gateway; die Configs von sensor haben weiter einen
        upload("{\"id\":\"gateway\",\"version\":3,\"major\":true,\"removes\":[\"name\"],\"supportedFrom\":3}").andExpect(status().isCreated());

        assertThat(file("gateway/v3.json")).exists();
        mvc.perform(get(gateway)).andExpect(header().string(V, "3")).andExpect(jsonPath("$.name").doesNotExist());
        mvc.perform(get(sensor)).andExpect(header().string(V, "3")).andExpect(jsonPath("$.name").value("Sensor Halle 3"));
        mvc.perform(get("/schemas/sensor")).andExpect(jsonPath("$.versions", hasSize(3)));
    }

    @Test
    void theIdIsMandatoryAndWellFormed() throws Exception {
        String fields = "\"fields\":[{\"name\":\"a\",\"type\":\"string\"}]";
        upload("{\"version\":1," + fields + "}").andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errors", hasItem(containsString("id"))));
        for (String id : new String[] {"", "Sensor", "../x", "a/b", "-x", "a b"}) {
            upload("{\"id\":\"" + id + "\",\"version\":1," + fields + "}").andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.errors", hasItem(containsString("id"))));
        }
        // ein Tippfehler in der ID darf nicht unbemerkt ein zweites Schema anfangen
        upload("{\"id\":\"sensr\",\"version\":4," + fields + "}").andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errors", hasItem(containsString("sensr"))));
        mvc.perform(get("/schemas")).andExpect(jsonPath("$", hasSize(2)));
    }

    @Test
    void theBrowserGroupsBySchema() throws Exception {
        String gateway = created("gateway", "{\"name\":\"Tor\"}");

        mvc.perform(get("/browser/schemas")).andExpect(jsonPath("$[*].id", contains("gateway", "sensor")))
                .andExpect(jsonPath("$[0].versions[1].fields[2].name").value("channel"));
        mvc.perform(get("/browser/configs")).andExpect(jsonPath("$[0].schema").value("gateway"));
        mvc.perform(get("/browser" + gateway)).andExpect(jsonPath("$.schema").value("gateway"))
                .andExpect(jsonPath("$.revisions[0].views", hasSize(2)));
    }
}

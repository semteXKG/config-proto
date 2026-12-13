package com.example.configproto.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.configproto.Fixtures;
import com.example.configproto.engine.Json;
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

/** POST /schemas/preview: zeigt, was eine Version mit den gespeicherten Configs macht, und ändert nichts. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class SchemaPreviewApiTest {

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

    private Path file(int version) {
        return Path.of(properties.schemaDir(), "sensor", "v" + version + ".json");
    }

    private ResultActions preview(String json) throws Exception {
        return mvc.perform(post("/schemas/preview").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions upload(String json) throws Exception {
        return mvc.perform(post("/schemas").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions patchConfig(String location, int version, String body) throws Exception {
        return mvc.perform(patch(location).header(V, version)
                .contentType(ConfigController.MERGE_PATCH_JSON).content(body));
    }

    private String create(int version, String body) throws Exception {
        return mvc.perform(post("/configs").header(S, "sensor").header(V, version).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
    }

    private String read(String location, int version) throws Exception {
        return mvc.perform(get(location).header(V, version)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private static final String SPEED = """
            {"id":"sensor","version":4,"major":true,
             "fields":[{"name":"speed","type":{"enum":["fast","slow"]},"default":"fast",
               "replaces":["timeoutMs"],"down":"lossy"}],
             "migration":{"up":[{"set":"speed","expr":"timeoutMs <= 1000 ? 'fast' : timeoutMs ? 'slow'"}],
               "down":[{"set":"timeoutMs","expr":"$lookup({'fast': 1000, 'slow': 30000}, speed)"}]},
             "retire":{"olderThan":3,"goneFrom":"2099-05-01T00:00:00Z"}}""";

    @Test
    void showsEachConfigBeforeAndAfterWithoutChangingAnything() throws Exception {
        String location = create(3, Fixtures.STORED);
        String before = read(location, 3);

        preview(SPEED).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("sensor")).andExpect(jsonPath("$.version").value(4))
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.configs", hasSize(1)))
                .andExpect(jsonPath("$.configs[0].id").value("cfg-1"))
                .andExpect(jsonPath("$.configs[0].problems").isEmpty())
                .andExpect(jsonPath("$.configs[0].before.timeoutMs").value(30000))
                .andExpect(jsonPath("$.configs[0].after.speed").value("slow"))
                .andExpect(jsonPath("$.configs[0].after.timeoutMs").doesNotExist())
                .andExpect(jsonPath("$.configs[0].olderVersions", hasSize(3)))
                .andExpect(jsonPath("$.configs[0].olderVersions[2].version").value(3))
                .andExpect(jsonPath("$.configs[0].olderVersions[2].changes").isEmpty())
                .andExpect(jsonPath("$.versions[1].status").value("DEPRECATED"))
                .andExpect(jsonPath("$.versions[1].sunset").value("2099-05-01T00:00:00Z"));

        mvc.perform(get("/schemas/sensor")).andExpect(jsonPath("$.versions", hasSize(3)))
                .andExpect(jsonPath("$.versions[1].status").value("SUPPORTED"));
        assertThat(file(4)).doesNotExist();
        assertThat(read(location, 3)).isEqualTo(before);
        upload(SPEED).andExpect(status().isCreated());
    }

    @Test
    void listsProblemsPerConfigThatTheUploadWouldRefuse() throws Exception {
        create(3, Fixtures.STORED);
        create(3, "{\"name\":\"x\",\"timeoutMs\":7}");

        preview(SPEED).andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(false))
                .andExpect(jsonPath("$.configs[0].problems").isEmpty())
                .andExpect(jsonPath("$.configs[1].id").value("cfg-2"))
                .andExpect(jsonPath("$.configs[1].problems[0].path").value("timeoutMs"))
                .andExpect(jsonPath("$.configs[1].problems[0].message").value(containsString("7")));
        upload(SPEED).andExpect(status().isUnprocessableEntity());
    }

    @Test
    void showsWhatOldClientsWouldLose() throws Exception {
        create(3, Fixtures.STORED);
        preview("{\"id\":\"sensor\",\"version\":4,\"major\":true,\"removes\":[\"timeoutMs\"]}").andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.configs[0].olderVersions[0].changes").isEmpty()) // v1 kennt timeoutMs nicht
                .andExpect(jsonPath("$.configs[0].olderVersions[2].changes[0].path").value("timeoutMs"))
                .andExpect(jsonPath("$.configs[0].olderVersions[2].changes[0].from").value(30000));
    }

    @Test
    void leavesOutVersionsThatEndWithTheUpload() throws Exception {
        create(3, Fixtures.STORED);
        preview("{\"id\":\"sensor\",\"version\":4,\"major\":true,\"removes\":[\"name\"],\"supportedFrom\":4}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.configs[0].olderVersions").isEmpty())
                .andExpect(jsonPath("$.versions[2].status").value("GONE"));
    }

    @Test
    void namesRevisionsThatWouldLeaveTheHistory() throws Exception {
        String location = create(3, "{\"name\":\"x\",\"timeoutMs\":30000}");
        patchConfig(location, 3, "{\"timeoutMs\":7}").andExpect(status().isOk());
        patchConfig(location, 3, "{\"timeoutMs\":1000}").andExpect(status().isOk());

        preview(SPEED).andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.configs[0].lostRevisions", hasSize(2)))
                .andExpect(jsonPath("$.configs[0].lostRevisions[0]").value(1))
                .andExpect(jsonPath("$.configs[0].lostRevisions[1]").value(2));
    }

    @Test
    void invalidDefinitionsGetTheSameAnswerAsAnUpload() throws Exception {
        preview("{\"id\":\"sensor\",\"version\":4,\"fields\":[{\"name\":\"zone\",\"type\":\"string\",\"required\":true}]}")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errors", hasItem(containsString("creatableFromOlder"))));
        preview("{\"id\":\"sensor\",\"version\":3,\"fields\":[]}").andExpect(status().isConflict());
    }

    @Test
    void aNewSchemaHasNoConfigsYet() throws Exception {
        preview("{\"id\":\"device\",\"version\":1,\"fields\":[{\"name\":\"a\",\"type\":\"string\"}]}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.configs").isEmpty());
        mvc.perform(get("/schemas/device")).andExpect(status().isNotFound());
    }
}

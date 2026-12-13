package com.example.configproto.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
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

/** POST /schemas: neue Version zur Laufzeit, mit Anheben der gespeicherten Configs. Jeder Test startet mit v1–v3. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class SchemaUploadApiTest {

    private static final String S = ConfigController.SCHEMA_HEADER;
    private static final String V = ConfigController.VERSION_HEADER;
    private static final String V4 = """
            {"id":"sensor","version":4,"fields":[
              {"name":"region","type":"string","default":"eu"},
              {"name":"profile","type":{"enum":["PERF","SAFE","ECO"]},"enumDownMapping":{"ECO":"SAFE"}}]}""";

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

    @Test
    void newVersionIsActiveImmediatelyAndStoredAsFile() throws Exception {
        upload(V4).andExpect(status().isCreated()).andExpect(header().string("Location", "/schemas/sensor/versions/4"));

        mvc.perform(get("/schemas/sensor")).andExpect(jsonPath("$.versions", hasSize(4)))
                .andExpect(jsonPath("$.versions[3].latest").value(true))
                .andExpect(jsonPath("$.versions[3].fields", hasItem("region")));
        mvc.perform(get("/schemas/sensor/versions/4")).andExpect(status().isOk())
                .andExpect(jsonPath("$.fields[0].default").value("eu"));
        assertThat(file(4)).content().contains("\"region\"");
    }

    @Test
    void storedConfigsMoveAlongAndOldClientsNoticeNothing() throws Exception {
        String location = create(3, Fixtures.STORED);
        patchConfig(location, 3, "{\"timeoutMs\":1}").andExpect(status().isOk());
        String v1Before = read(location, 1);

        upload(V4).andExpect(status().isCreated());

        // ohne Header gilt jetzt v4
        mvc.perform(get(location)).andExpect(header().string(V, "4")).andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.region").value("eu")).andExpect(jsonPath("$.profile").value("PERF"));
        assertThat(read(location, 1)).isEqualTo(v1Before);

        // ETags von vorher bleiben gültig, auch für ältere Revisionen
        patchConfig(location, 4, "{\"profile\":\"ECO\"}").andExpect(status().isOk());
        mvc.perform(patch(location).header(V, 1).header("If-Match", "\"1\"")
                        .contentType(ConfigController.MERGE_PATCH_JSON).content("{\"port\":9090}"))
                .andExpect(status().isOk());
        mvc.perform(get(location)).andExpect(jsonPath("$.url").value("http://10.0.4.12:9090"))
                .andExpect(jsonPath("$.profile").value("ECO")).andExpect(jsonPath("$.timeoutMs").value(1));
    }

    @Test
    void releasedVersionsAreImmutable() throws Exception {
        String before = Files.readString(file(3));
        upload(V4.replace("\"version\":4", "\"version\":3")).andExpect(status().isConflict());
        assertThat(file(3)).hasContent(before);
        upload(V4.replace("\"version\":4", "\"version\":5")).andExpect(status().isUnprocessableEntity());
    }

    @Test
    void invalidDefinitionsChangeNothing() throws Exception {
        upload("{\"id\":\"sensor\",\"version\":4,\"fields\":[{\"name\":\"zone\",\"type\":\"string\",\"required\":true}]}")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error").value("schema-definition"))
                .andExpect(jsonPath("$.errors", hasItem(containsString("creatableFromOlder"))));
        upload("{kaputt").andExpect(status().isUnprocessableEntity());

        mvc.perform(get("/schemas/sensor")).andExpect(jsonPath("$.versions", hasSize(3)));
        mvc.perform(get("/schemas/sensor/versions/4")).andExpect(status().isNotFound());
        assertThat(file(4)).doesNotExist();
    }

    @Test
    void refusesAVersionThatWouldLoseStoredData() throws Exception {
        String location = create(3, "{\"name\":\"x\",\"timeoutMs\":7}");

        // timeoutMs ginge verloren, weil die Vorlage ohne profile keinen Wert ergibt
        upload("""
                {"id":"sensor","version":4,"major":true,"fields":[{"name":"tuning","type":"string",
                  "replaces":["profile","timeoutMs"],"derived":"{profile}/{timeoutMs}","down":"lossy",
                  "downPattern":"(?<profile>[^/]*)/(?<timeoutMs>.*)"}]}""")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations[0].path").value(containsString("timeoutMs")))
                .andExpect(jsonPath("$.violations[0].path").value(containsString("cfg-1")));

        mvc.perform(get(location)).andExpect(jsonPath("$.timeoutMs").value(7));
        assertThat(file(4)).doesNotExist();
    }

    private static final String SECONDS = """
            {"id":"sensor","version":4,"major":true,
             "fields":[{"name":"timeoutS","type":"int","default":5,"replaces":["timeoutMs"],"down":"lossy"}],
             "migration":{"up":[{"scale":"timeoutMs","to":"timeoutS","divisor":1000}],
                          "down":[{"scale":"timeoutS","to":"timeoutMs","factor":1000}]}}""";

    @Test
    void migrationStepsConvertStoredConfigs() throws Exception {
        String location = create(3, Fixtures.STORED);
        upload(SECONDS).andExpect(status().isCreated());

        mvc.perform(get(location)).andExpect(jsonPath("$.timeoutS").value(30))
                .andExpect(jsonPath("$.timeoutMs").doesNotExist());
        patchConfig(location, 2, "{\"timeoutMs\":45000}").andExpect(status().isOk());
        mvc.perform(get(location)).andExpect(jsonPath("$.timeoutS").value(45));
        patchConfig(location, 2, "{\"timeoutMs\":45500}").andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations[0].path").value("timeoutMs"));

        mvc.perform(get("/browser/schemas"))
                .andExpect(jsonPath("$[1].versions[3].fields[3].migrationUp[0]").value("timeoutS = timeoutMs ÷ 1000"))
                .andExpect(jsonPath("$[1].versions[3].fields[3].migrationDown[0]").value("timeoutMs = timeoutS × 1000"))
                .andExpect(jsonPath("$[1].versions[3].fields[3].ownMigration").value(false));
    }

    @Test
    void refusesMigrationStepsThatWouldRoundStoredValues() throws Exception {
        String location = create(3, "{\"name\":\"x\",\"timeoutMs\":1500}");

        upload(SECONDS).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations[0].path").value(containsString("timeoutMs")))
                .andExpect(jsonPath("$.violations[0].message").value(containsString("1500")));
        mvc.perform(get(location)).andExpect(jsonPath("$.timeoutMs").value(1500));
    }

    @Test
    void anOldRevisionThatCannotBeConvertedLeavesTheHistoryInsteadOfBlocking() throws Exception {
        String location = create(3, "{\"name\":\"x\",\"timeoutMs\":2000}");
        patchConfig(location, 3, "{\"timeoutMs\":1500}").andExpect(status().isOk());
        patchConfig(location, 3, "{\"timeoutMs\":3000}").andExpect(status().isOk());

        upload(SECONDS).andExpect(status().isCreated());

        mvc.perform(get(location)).andExpect(header().string("ETag", "\"3\""))
                .andExpect(jsonPath("$.timeoutS").value(3));
        for (int gone = 1; gone <= 2; gone++) {
            mvc.perform(patch(location).header(V, 4).header("If-Match", "\"" + gone + "\"")
                            .contentType(ConfigController.MERGE_PATCH_JSON).content("{\"name\":\"y\"}"))
                    .andExpect(status().isPreconditionFailed());
        }
    }

    /** Beispiel aus dem README. */
    private static final String COMPUTED = """
            {"id":"sensor","version":4,"major":true,
             "fields":[
               {"name":"speed","type":{"enum":["fast","normal","slow"]},"default":"normal",
                "replaces":["timeoutMs"],"down":"lossy"},
               {"name":"labels","down":"lossy","type":{"array":{"object":[
                 {"name":"id","type":"string","required":true},{"name":"key","type":"string","required":true},
                 {"name":"value","type":"string"},{"name":"color","type":"string"}]}}}],
             "migration":{
               "up":[
                 {"set":"speed","expr":"timeoutMs <= 1000 ? 'fast' : timeoutMs <= 5000 ? 'normal' : timeoutMs ? 'slow'"},
                 {"set":"labels","expr":"[labels.{'id': id, 'key': key, 'value': value, 'color': key = 'zone' ? 'blue' : 'grey'}]"}],
               "down":[
                 {"set":"timeoutMs","expr":"$lookup({'fast': 1000, 'normal': 5000, 'slow': 30000}, speed)"},
                 {"set":"labels","expr":"[labels.{'id': id, 'key': key, 'value': value}]"}]}}""";

    @Test
    void expressionsComputeStoredConfigs() throws Exception {
        String location = create(3, Fixtures.STORED);
        String withoutOptional = create(3, "{\"name\":\"x\",\"labels\":[{\"id\":\"a\",\"key\":\"k\"}]}");
        String v2Before = read(location, 2);
        upload(COMPUTED).andExpect(status().isCreated());

        mvc.perform(get(location)).andExpect(jsonPath("$.speed").value("slow"))
                .andExpect(jsonPath("$.labels[0].color").value("blue"))
                .andExpect(jsonPath("$.labels[1].color").value("grey"));
        mvc.perform(get(withoutOptional)).andExpect(jsonPath("$.speed").value("normal"))
                .andExpect(jsonPath("$.labels[0].value").doesNotExist());
        assertThat(Json.parse(read(location, 2))).isEqualTo(Json.parse(v2Before));

        patchConfig(location, 4, "{\"labels\":[{\"id\":\"l1\",\"key\":\"zone\",\"color\":\"red\"}]}").andExpect(status().isOk());
        patchConfig(location, 2, "{\"timeoutMs\":1000}").andExpect(status().isOk());
        mvc.perform(get(location)).andExpect(jsonPath("$.speed").value("fast"))
                .andExpect(jsonPath("$.labels[0].color").value("red"));
        patchConfig(location, 2, "{\"timeoutMs\":500}").andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations[0].path").value("timeoutMs"));
    }

    @Test
    void failingExpressionsAreReportedWithoutBlockingOtherVersions() throws Exception {
        String portAsText = """
                {"id":"sensor","version":4,"fields":[{"name":"timeoutMs","type":"string","default":"5000","down":"map"}],
                 "migration":{"up":[{"set":"timeoutMs","expr":"timeoutMs < 10 ? $error('zu klein') : $string(timeoutMs)"}],
                              "down":[{"set":"timeoutMs","expr":"$number(timeoutMs)"}]}}""";
        String location = create(3, "{\"name\":\"x\",\"timeoutMs\":7}");
        upload(portAsText).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations[0].path").value("cfg-1, timeoutMs"))
                .andExpect(jsonPath("$.violations[0].message").value(containsString("zu klein")));
        assertThat(file(4)).doesNotExist();

        patchConfig(location, 3, "{\"timeoutMs\":70}").andExpect(status().isOk());
        upload(portAsText).andExpect(status().isCreated());
        patchConfig(location, 3, "{\"timeoutMs\":8}").andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error").value("migration"));
        patchConfig(location, 4, "{\"timeoutMs\":\"lange\"}").andExpect(status().isOk());

        mvc.perform(get(location).header(V, 3)).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations[0].path").value("timeoutMs"));
        mvc.perform(get(location)).andExpect(jsonPath("$.timeoutMs").value("lange"));
        mvc.perform(get("/browser" + location)).andExpect(status().isOk())
                .andExpect(jsonPath("$.revisions[0].views[2].error").value(containsString("lange")))
                .andExpect(jsonPath("$.revisions[0].views[3].document.timeoutMs").value("lange"));
    }

    @Test
    void newRequiredFieldWithDefaultDoesNotBlockOldClients() throws Exception {
        String location = create(1, "{\"name\":\"x\",\"host\":\"h\"}");
        upload("{\"id\":\"sensor\",\"version\":4,\"fields\":[{\"name\":\"zone\",\"type\":\"string\",\"required\":true,\"default\":\"eu\"}]}")
                .andExpect(status().isCreated());

        mvc.perform(put(location).header(V, 1).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"y\"}")).andExpect(status().isOk());
        mvc.perform(get(location)).andExpect(jsonPath("$.zone").value("eu"));
    }

    @Test
    void removingARequiredFieldEitherNeedsAReplacementOrEndsSupport() throws Exception {
        String location = create(3, Fixtures.STORED);
        String v4 = "{\"id\":\"sensor\",\"version\":4,\"major\":true,\"removes\":[\"name\"]";

        upload(v4 + "}").andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errors", hasItem(containsString("supportedFrom"))));
        assertThat(file(4)).doesNotExist();
        mvc.perform(get(location).header(V, 1)).andExpect(jsonPath("$.name").value("Sensor Halle 3"));

        upload(v4 + ",\"supportedFrom\":4}").andExpect(status().isCreated());
        mvc.perform(get(location)).andExpect(status().isOk()).andExpect(header().string(V, "4"));
        for (int old = 1; old <= 3; old++) {
            mvc.perform(get(location).header(V, old)).andExpect(status().isGone());
            patchConfig(location, old, "{}").andExpect(status().isGone())
                    .andExpect(jsonPath("$.versionStatus").value("GONE"));
        }
        mvc.perform(get("/schemas/sensor")).andExpect(jsonPath("$.versions[0].status").value("GONE"))
                .andExpect(jsonPath("$.versions[3].status").value("SUPPORTED"));
    }

    @Test
    void aNewEnumValueWithoutMappingIsUnknownToOldClients() throws Exception {
        upload("{\"id\":\"sensor\",\"version\":4,\"fields\":[{\"name\":\"profile\",\"type\":{\"enum\":[\"PERF\",\"SAFE\",\"ECO\"]}}]}")
                .andExpect(status().isCreated());
        String location = create(4, "{\"name\":\"x\",\"profile\":\"ECO\"}");

        for (String body : new String[] {read(location, 1).replace("\"x\"", "\"y\""), "{\"mode\":\"UNKNOWN_MIGRATION\"}"}) {
            patchConfig(location, 1, body).andExpect(status().isOk())
                    .andExpect(jsonPath("$.mode").value("UNKNOWN_MIGRATION"));
        }
        mvc.perform(get(location)).andExpect(jsonPath("$.name").value("y")).andExpect(jsonPath("$.profile").value("ECO"))
                .andExpect(header().string("ETag", "\"2\""));
        patchConfig(location, 1, "{\"mode\":\"safe\"}").andExpect(status().isOk());
        mvc.perform(get(location)).andExpect(jsonPath("$.profile").value("SAFE"));

        mvc.perform(get("/browser/schemas"))
                .andExpect(jsonPath("$[1].versions[3].fields[2].unknownToOlder[0]").value("ECO"))
                .andExpect(jsonPath("$[1].versions[2].fields[2].unknownToOlder").isEmpty());
    }
}

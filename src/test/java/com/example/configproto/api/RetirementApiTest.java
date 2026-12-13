package com.example.configproto.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.configproto.Fixtures;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Geplantes Ende alter Versionen über die API: was ein REST-Client davon in jeder Phase erfährt. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class RetirementApiTest {

    private static final String S = ConfigController.SCHEMA_HEADER;
    private static final String V = ConfigController.VERSION_HEADER;
    private static final String V4 = """
            {"id":"sensor","version":4,"fields":[],
             "retire":{"olderThan":4,"readOnlyFrom":"2027-03-01T00:00:00Z","goneFrom":"2027-05-03T00:00:00Z"}}""";

    static final class TestClock extends Clock {
        private volatile Instant now = Instant.parse("2027-01-04T10:00:00Z");

        void set(String instant) {
            now = Instant.parse(instant);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static final TestClock CLOCK = new TestClock();

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        Clock testClock() {
            return CLOCK;
        }
    }

    @TempDir
    static Path root;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ConfigProperties properties;

    private String location;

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

    @BeforeEach
    void createConfig() throws Exception {
        CLOCK.set("2027-01-04T10:00:00Z");
        location = mvc.perform(post("/configs").header(S, "sensor").header(V, 3)
                        .contentType(MediaType.APPLICATION_JSON).content(Fixtures.STORED))
                .andExpect(status().isCreated()).andReturn().getResponse().getHeader("Location");
    }

    private ResultActions upload(String json) throws Exception {
        return mvc.perform(post("/schemas").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions read(int version) throws Exception {
        return mvc.perform(get(location).header(V, version));
    }

    private ResultActions write(int version, String body) throws Exception {
        return mvc.perform(put(location).header(V, version).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static void assertAnnounced(ResultActions answer, String state) throws Exception {
        answer.andExpect(header().string("Config-Schema", "sensor"))
                .andExpect(header().string(V, "2"))
                .andExpect(header().string("Config-Schema-Status", state))
                .andExpect(header().string("Config-Schema-Latest", "4"))
                .andExpect(header().string("Deprecation", "@1799056800"))
                .andExpect(header().string("Config-Schema-Read-Only-From", "2027-03-01T00:00:00Z"))
                .andExpect(header().string("Sunset", "Mon, 03 May 2027 00:00:00 GMT"))
                .andExpect(header().stringValues("Link", "</schemas/sensor>; rel=\"deprecation\"; type=\"application/json\""));
    }

    @Test
    void uploadingANewVersionStartsTheCountdownForOldOnes() throws Exception {
        read(2).andExpect(status().isOk()).andExpect(header().string("Config-Schema-Status", "SUPPORTED"))
                .andExpect(header().doesNotExist("Deprecation")).andExpect(header().doesNotExist("Link"));

        // Der Server trägt den Beginn ein, damit er nach einem Neustart noch bekannt ist.
        upload(V4).andExpect(status().isCreated())
                .andExpect(jsonPath("$.retire.deprecatedFrom").value("2027-01-04T10:00:00Z"));
        assertThat(Files.readString(Path.of(properties.schemaDir(), "sensor", "v4.json"))).contains("2027-01-04T10:00:00Z");

        assertAnnounced(read(2).andExpect(status().isOk()), "DEPRECATED");
        assertAnnounced(write(2, "{\"timeoutMs\":1}").andExpect(status().isOk()), "DEPRECATED");

        CLOCK.set("2027-03-01T00:00:00Z");
        assertAnnounced(read(2).andExpect(status().isOk()), "READ_ONLY");
        assertAnnounced(write(2, "{\"timeoutMs\":2}").andExpect(status().isGone())
                .andExpect(jsonPath("$.versionStatus").value("READ_ONLY"))
                .andExpect(jsonPath("$.latestVersion").value(4))
                .andExpect(jsonPath("$.supportedVersions[0]").value(4)), "READ_ONLY");

        CLOCK.set("2027-05-03T00:00:00Z");
        read(2).andExpect(status().isGone())
                .andExpect(jsonPath("$.versionStatus").value("GONE"))
                .andExpect(jsonPath("$.latestVersion").value(4))
                .andExpect(header().string("Config-Schema-Status", "GONE"))
                .andExpect(header().string("Sunset", "Mon, 03 May 2027 00:00:00 GMT"));
        read(4).andExpect(status().isOk()).andExpect(jsonPath("$.timeoutMs").value(1))
                .andExpect(header().string("Config-Schema-Status", "SUPPORTED"));
    }

    @Test
    void errorsCarryTheHeadersToo() throws Exception {
        upload(V4).andExpect(status().isCreated());

        assertAnnounced(write(2, "{\"nope\":1}").andExpect(status().isUnprocessableEntity()), "DEPRECATED");
        assertAnnounced(write(2, "{kaputt").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad-request")), "DEPRECATED");
        assertAnnounced(mvc.perform(put(location).header(V, 2).header("If-Match", "\"99\"")
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isPreconditionFailed()), "DEPRECATED");
        assertAnnounced(mvc.perform(post("/configs").header(S, "sensor").header(V, 2)
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnprocessableEntity()), "DEPRECATED");
    }

    @Test
    void unknownVersionsLearnWhichOnesExist() throws Exception {
        upload(V4).andExpect(status().isCreated());

        read(9).andExpect(status().isBadRequest()).andExpect(jsonPath("$.latestVersion").value(4))
                .andExpect(jsonPath("$.supportedVersions", hasItem(2)))
                .andExpect(header().string("Config-Schema-Latest", "4")).andExpect(header().doesNotExist("Config-Schema-Status"));
        read(0).andExpect(status().isGone()).andExpect(jsonPath("$.latestVersion").value(4));
        mvc.perform(get(location).header(V, "x")).andExpect(status().isBadRequest())
                .andExpect(header().string("Config-Schema-Latest", "4"));
        mvc.perform(get("/configs/gibtsnicht").header(V, 2)).andExpect(status().isNotFound())
                .andExpect(header().doesNotExist("Config-Schema-Latest"));
    }

    @Test
    void schemasListTheDates() throws Exception {
        upload(V4).andExpect(status().isCreated());

        for (String path : new String[] {"/schemas/sensor", "/browser/schemas"}) {
            String versions = path.startsWith("/browser") ? "$[1].versions" : "$.versions";
            mvc.perform(get(path))
                    .andExpect(jsonPath(versions + "[1].status").value("DEPRECATED"))
                    .andExpect(jsonPath(versions + "[1].deprecation").value("2027-01-04T10:00:00Z"))
                    .andExpect(jsonPath(versions + "[1].readOnlyFrom").value("2027-03-01T00:00:00Z"))
                    .andExpect(jsonPath(versions + "[1].sunset").value("2027-05-03T00:00:00Z"))
                    // steht in application.yml und geht dem Plan vor
                    .andExpect(jsonPath(versions + "[0].sunset").value("2027-06-30T00:00:00Z"))
                    .andExpect(jsonPath(versions + "[3].sunset").doesNotExist());
        }
    }

    /** Ein Tippfehler im Jahr soll nicht alle Clients auf einen Schlag aussperren. */
    @Test
    void datesInThePastAreRefusedOnUpload() throws Exception {
        for (String past : new String[] {V4.replace("2027-05", "2026-05").replace("2027-03", "2026-03"),
                V4.replace("\"readOnlyFrom\":\"2027-03-01", "\"deprecatedFrom\":\"2026-01-01T00:00:00Z\",\"readOnlyFrom\":\"2026-03-01")}) {
            upload(past).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.errors", hasItem(containsString("schon vorbei"))));
        }
        read(2).andExpect(status().isOk()).andExpect(header().string("Config-Schema-Status", "SUPPORTED"));
    }
}

package com.example.configproto.api;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.configproto.Fixtures;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** Lesende Endpunkte und Seite des Datenbrowsers. */
@SpringBootTest
@AutoConfigureMockMvc
class BrowserApiTest {

    private static final String S = ConfigController.SCHEMA_HEADER;
    private static final String V = ConfigController.VERSION_HEADER;
    private static final MediaType MERGE_PATCH = MediaType.parseMediaType(ConfigController.MERGE_PATCH_JSON);

    @Autowired
    private MockMvc mvc;

    private String create(int version, String body) throws Exception {
        String location = mvc.perform(post("/configs").header(S, "sensor").header(V, version)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getHeader("Location");
        return location.substring(location.lastIndexOf('/') + 1);
    }

    private void patchConfig(String id, int version, String body) throws Exception {
        mvc.perform(patch("/configs/" + id).header(V, version).contentType(MERGE_PATCH).content(body))
                .andExpect(status().isOk());
    }

    @Test
    void pageIsServedAtTheRoot() throws Exception {
        mvc.perform(get("/")).andExpect(status().isOk()).andExpect(forwardedUrl("index.html"));
        mvc.perform(get("/index.html")).andExpect(status().isOk())
                .andExpect(content().string(containsString("browser.js")));
    }

    @Test
    void listsConfigsWithCurrentRevision() throws Exception {
        String id = create(3, Fixtures.STORED);
        patchConfig(id, 1, "{\"port\":9090}");

        mvc.perform(get("/browser/configs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id == '" + id + "')].revision").value(hasItem(2)));
    }

    @Test
    void showsWhatEachRevisionChangedAndWhoWroteIt() throws Exception {
        String id = create(3, Fixtures.STORED);
        patchConfig(id, 1, "{\"port\":9090}");

        mvc.perform(get("/browser/configs/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revisions", hasSize(2)))
                .andExpect(jsonPath("$.revisions[0].number").value(2))
                .andExpect(jsonPath("$.revisions[0].writtenBy").value(1))
                .andExpect(jsonPath("$.revisions[0].writtenAt").exists())
                .andExpect(jsonPath("$.revisions[0].changes", hasSize(1)))
                .andExpect(jsonPath("$.revisions[0].changes[0].path").value("url"))
                .andExpect(jsonPath("$.revisions[0].changes[0].from").value("http://10.0.4.12:8080"))
                .andExpect(jsonPath("$.revisions[0].changes[0].to").value("http://10.0.4.12:9090"))
                .andExpect(jsonPath("$.revisions[1].writtenBy").value(3))
                .andExpect(jsonPath("$.revisions[1].changes").doesNotExist());
    }

    @Test
    void showsTheViewOfEveryVersionAndMarksDefaults() throws Exception {
        String id = create(1, "{\"name\":\"Neu\",\"host\":\"h\",\"port\":80}");

        mvc.perform(get("/browser/configs/" + id))
                .andExpect(jsonPath("$.revisions[0].stored.timeoutMs").doesNotExist())
                .andExpect(jsonPath("$.revisions[0].views", hasSize(3)))
                .andExpect(jsonPath("$.revisions[0].views[0].document.port").value(80))
                .andExpect(jsonPath("$.revisions[0].views[0].defaults", hasSize(0)))
                .andExpect(jsonPath("$.revisions[0].views[0].incomplete", hasSize(0)))
                .andExpect(jsonPath("$.revisions[0].views[1].document.timeoutMs").value(5000))
                .andExpect(jsonPath("$.revisions[0].views[1].defaults", hasSize(2)))
                .andExpect(jsonPath("$.revisions[0].views[2].defaults", hasItem("timeoutMs")));
    }

    @Test
    void marksFieldsAnOlderVersionOnlySeesPartially() throws Exception {
        String id = create(3, "{\"name\":\"x\",\"url\":\"https://h:8443/api\",\"timeoutMs\":1}");

        // timeoutMs ist in v1 unsichtbar, nicht unvollständig
        mvc.perform(get("/browser/configs/" + id))
                .andExpect(jsonPath("$.revisions[0].views[0].incomplete", hasSize(2)))
                .andExpect(jsonPath("$.revisions[0].views[0].incomplete[0]").value("host"))
                .andExpect(jsonPath("$.revisions[0].views[0].incomplete[1]").value("port"))
                .andExpect(jsonPath("$.revisions[0].views[2].incomplete", hasSize(0)));
    }

    @Test
    void unknownConfigIs404() throws Exception {
        mvc.perform(get("/browser/configs/gibtsnicht")).andExpect(status().isNotFound());
    }

    @Test
    void describesSchemasWithTheirDeclarations() throws Exception {
        mvc.perform(get("/browser/schemas"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[1].versions", hasSize(3)))
                .andExpect(jsonPath("$[1].versions[0].status").value("DEPRECATED"))
                .andExpect(jsonPath("$[1].versions[1].fields[4].name").value("timeoutMs"))
                .andExpect(jsonPath("$[1].versions[1].fields[4].default").value(5000))
                .andExpect(jsonPath("$[1].versions[1].fields[4].ownMigration").value(false))
                .andExpect(jsonPath("$[1].versions[1].fields[5].type.kind").value("array"))
                .andExpect(jsonPath("$[1].versions[1].fields[5].type.element.fields[0].required").value(true))
                .andExpect(jsonPath("$[1].versions[2].fields[1].name").value("url"))
                .andExpect(jsonPath("$[1].versions[2].fields[1].down").value("LOSSY"))
                .andExpect(jsonPath("$[1].versions[2].fields[1].replaces", hasSize(2)))
                .andExpect(jsonPath("$[1].versions[2].fields[1].ownMigration").value(false))
                .andExpect(jsonPath("$[1].versions[2].fields[1].derived").value("http://{host}[:{port}]"))
                .andExpect(jsonPath("$[1].versions[2].fields[2].type.values", hasItem("PERF")))
                .andExpect(jsonPath("$[1].versions[2].fields[2].enumDownMapping.PERF").value("fast"));
    }
}

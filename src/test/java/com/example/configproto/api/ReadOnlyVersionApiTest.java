package com.example.configproto.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.configproto.Fixtures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** Szenario 10: Writes in einer READ_ONLY-Version werden mit 410 abgelehnt, Lesen geht weiter. */
@SpringBootTest(properties = {"config.schemas.sensor.versions.2.status=READ_ONLY",
        "config.schemas.sensor.versions.2.deprecation=2026-01-01T00:00:00Z", "config.schemas.sensor.versions.1.status=GONE"})
@AutoConfigureMockMvc
class ReadOnlyVersionApiTest {

    private static final String S = ConfigController.SCHEMA_HEADER;
    private static final String V = ConfigController.VERSION_HEADER;

    @Autowired
    private MockMvc mvc;

    @Test
    @DisplayName("10: Write in READ_ONLY-Version → 410, Lesen bleibt erlaubt")
    void scenario10_writesInReadOnlyVersionAreGone() throws Exception {
        String location = mvc.perform(post("/configs").header(S, "sensor").header(V, "3")
                        .contentType(MediaType.APPLICATION_JSON).content(Fixtures.STORED))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getHeader("Location");

        String v2 = mvc.perform(get(location).header(V, "2"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        mvc.perform(put(location).header(V, "2").contentType(MediaType.APPLICATION_JSON).content(v2))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.versionStatus").value("READ_ONLY"));
        mvc.perform(patch(location).header(V, "2")
                        .contentType(MediaType.parseMediaType("application/merge-patch+json"))
                        .content("{\"timeoutMs\":1}"))
                .andExpect(status().isGone());
        mvc.perform(post("/configs").header(S, "sensor").header(V, "2").contentType(MediaType.APPLICATION_JSON).content(v2))
                .andExpect(status().isGone());
    }

    @Test
    void goneVersionCannotEvenBeRead() throws Exception {
        String location = mvc.perform(post("/configs").header(S, "sensor").header(V, "3")
                        .contentType(MediaType.APPLICATION_JSON).content(Fixtures.STORED))
                .andReturn().getResponse().getHeader("Location");

        mvc.perform(get(location).header(V, "1")).andExpect(status().isGone());
    }
}

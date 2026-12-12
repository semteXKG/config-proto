package com.example.configproto.api;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.configproto.Fixtures;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest
@AutoConfigureMockMvc
class ConfigApiTest {

    private static final String S = ConfigController.SCHEMA_HEADER;
    private static final String V = ConfigController.VERSION_HEADER;
    private static final MediaType MERGE_PATCH = MediaType.parseMediaType("application/merge-patch+json");

    @Autowired
    private MockMvc mvc;

    private String createInitial() throws Exception {
        MvcResult r = mvc.perform(post("/configs").header(S, "sensor").header(V, "3")
                        .contentType(MediaType.APPLICATION_JSON).content(Fixtures.STORED))
                .andExpect(status().isCreated())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(header().string("Location", startsWith("/configs/")))
                .andReturn();
        String location = r.getResponse().getHeader("Location");
        return location.substring(location.lastIndexOf('/') + 1);
    }

    private String getBody(String id, int version) throws Exception {
        return mvc.perform(get("/configs/" + id).header(V, version))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    @Test
    void getWithoutVersionHeaderReturnsLatest() throws Exception {
        String id = createInitial();

        mvc.perform(get("/configs/" + id))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(header().string(V, "3"))
                .andExpect(jsonPath("$.url").value("http://10.0.4.12:8080"))
                .andExpect(jsonPath("$.labels", hasSize(2)));
    }

    @Test
    void getInV1ShowsHostPortModeAndDeprecationHeaders() throws Exception {
        String id = createInitial();

        mvc.perform(get("/configs/" + id).header(V, "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.host").value("10.0.4.12"))
                .andExpect(jsonPath("$.port").value(8080))
                .andExpect(jsonPath("$.mode").value("fast"))
                .andExpect(jsonPath("$.timeoutMs").doesNotExist())
                .andExpect(header().exists("Deprecation"))
                .andExpect(header().exists("Sunset"));
    }

    @Test
    void scenario01_putInV1ChangesPortAndKeepsV3Fields() throws Exception {
        String id = createInitial();
        String body = getBody(id, 1).replace("8080", "9090");

        mvc.perform(put("/configs/" + id).header(V, "1").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.port").value(9090));

        mvc.perform(get("/configs/" + id).header(V, "3"))
                .andExpect(jsonPath("$.url").value("http://10.0.4.12:9090"))
                .andExpect(jsonPath("$.timeoutMs").value(30000))
                .andExpect(jsonPath("$.labels", hasSize(2)));
    }

    @Test
    void scenario02_unchangedPutIsNoOpWithoutNewRevision() throws Exception {
        String id = createInitial();

        mvc.perform(put("/configs/" + id).header(V, "1")
                        .contentType(MediaType.APPLICATION_JSON).content(getBody(id, 1)))
                .andExpect(status().isOk())
                .andExpect(header().string("Config-Write", "no-op"))
                .andExpect(header().string("ETag", "\"1\""));

        mvc.perform(get("/configs/" + id)).andExpect(header().string("ETag", "\"1\""));
    }

    @Test
    void scenario05_staleIfMatchWithConcurrentHostChangeIs409() throws Exception {
        String id = createInitial();
        String v1AtRev1 = getBody(id, 1);

        String hostChanged = getBody(id, 3).replace("10.0.4.12", "10.0.4.99");
        mvc.perform(put("/configs/" + id).header(V, "3").contentType(MediaType.APPLICATION_JSON).content(hostChanged))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""));

        mvc.perform(put("/configs/" + id).header(V, "1").header("If-Match", "\"1\"")
                        .contentType(MediaType.APPLICATION_JSON).content(v1AtRev1.replace("8080", "9090")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.conflicts", hasSize(1)))
                .andExpect(jsonPath("$.conflicts[0].path").value("url"))
                .andExpect(jsonPath("$.conflicts[0].from").value("http://10.0.4.12:8080"))
                .andExpect(jsonPath("$.conflicts[0].to").value("http://10.0.4.12:9090"))
                .andExpect(jsonPath("$.conflicts[0].stored").value("http://10.0.4.99:8080"));
    }

    @Test
    void ifMatchOnUnknownRevisionIs412() throws Exception {
        String id = createInitial();

        mvc.perform(put("/configs/" + id).header(V, "1").header("If-Match", "\"99\"")
                        .contentType(MediaType.APPLICATION_JSON).content(getBody(id, 1)))
                .andExpect(status().isPreconditionFailed());
    }

    @Test
    void scenario07_fidelityViolationIs422WithClientPath() throws Exception {
        String id = createInitial();
        String withPath = getBody(id, 3).replace("http://10.0.4.12:8080", "https://10.0.4.12:8443/api");
        mvc.perform(put("/configs/" + id).header(V, "3").contentType(MediaType.APPLICATION_JSON).content(withPath))
                .andExpect(status().isOk());

        mvc.perform(patch("/configs/" + id).header(V, "1").contentType(MERGE_PATCH).content("{\"port\":9090}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error").value("fidelity"))
                .andExpect(jsonPath("$.violations[0].path").value("port"));
    }

    @Test
    void scenario09_createViaV1StoresValidV3Object() throws Exception {
        MvcResult r = mvc.perform(post("/configs").header(S, "sensor").header(V, "1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Neu\",\"host\":\"10.0.0.1\",\"port\":80,\"mode\":\"safe\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.host").value("10.0.0.1"))
                .andReturn();
        String location = r.getResponse().getHeader("Location");

        mvc.perform(get(location).header(V, "3"))
                .andExpect(jsonPath("$.url").value("http://10.0.0.1:80"))
                .andExpect(jsonPath("$.profile").value("SAFE"))
                .andExpect(jsonPath("$.timeoutMs").value(5000))
                .andExpect(jsonPath("$.labels", hasSize(0)));
    }

    @Test
    void mergePatchInV1IsAppliedAsDiff() throws Exception {
        String id = createInitial();

        mvc.perform(patch("/configs/" + id).header(V, "1").contentType(MERGE_PATCH).content("{\"port\":9090}"))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.port").value(9090));

        mvc.perform(get("/configs/" + id))
                .andExpect(jsonPath("$.url").value("http://10.0.4.12:9090"))
                .andExpect(jsonPath("$.timeoutMs").value(30000));
    }

    @Test
    void mergePatchNullDeletesOptionalField() throws Exception {
        String id = createInitial();

        mvc.perform(patch("/configs/" + id).header(V, "2").contentType(MERGE_PATCH).content("{\"timeoutMs\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timeoutMs").value(5000));
    }

    @Test
    void validationErrorsAre422() throws Exception {
        String id = createInitial();

        mvc.perform(patch("/configs/" + id).header(V, "1").contentType(MERGE_PATCH).content("{\"mode\":\"turbo\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error").value("validation"))
                .andExpect(jsonPath("$.violations[0].path").value("mode"));
    }

    @Test
    void unknownConfigIs404() throws Exception {
        mvc.perform(get("/configs/does-not-exist")).andExpect(status().isNotFound());
    }

    @Test
    void versionOutsideSupportWindowIs410AndGarbageIs400() throws Exception {
        String id = createInitial();

        mvc.perform(get("/configs/" + id).header(V, "0")).andExpect(status().isGone());
        mvc.perform(get("/configs/" + id).header(V, "abc")).andExpect(status().isBadRequest());
        mvc.perform(get("/configs/" + id).header(V, "4")).andExpect(status().isBadRequest());
    }

    @Test
    void schemasListsVersionsWithStatus() throws Exception {
        mvc.perform(get("/schemas/sensor"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions", hasSize(3)))
                .andExpect(jsonPath("$.versions[0].version").value(1))
                .andExpect(jsonPath("$.versions[0].status").value("DEPRECATED"))
                .andExpect(jsonPath("$.versions[2].status").value("SUPPORTED"))
                .andExpect(jsonPath("$.versions[2].latest").value(true));
    }
}

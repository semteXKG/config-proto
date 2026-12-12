package com.example.configproto.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.configproto.engine.Json;
import org.junit.jupiter.api.Test;

class InMemoryConfigStoreTest {

    @Test
    void keepsLimitedRevisionHistory() {
        InMemoryConfigStore store = new InMemoryConfigStore(2);
        String id = store.create(Json.parse("{\"v\":1}")).id();
        store.append(id, 1, Json.parse("{\"v\":2}"));
        store.append(id, 2, Json.parse("{\"v\":3}"));

        assertThat(store.current(id)).hasValueSatisfying(r -> assertThat(r.number()).isEqualTo(3));
        assertThat(store.revision(id, 2)).isPresent();
        assertThat(store.revision(id, 1)).isEmpty();
    }

    @Test
    void returnedDocumentsAreCopies() {
        InMemoryConfigStore store = new InMemoryConfigStore(5);
        String id = store.create(Json.parse("{\"v\":1}")).id();

        ((com.fasterxml.jackson.databind.node.ObjectNode) store.current(id).orElseThrow().document()).put("v", 99);

        assertThat(store.current(id).orElseThrow().document().get("v").asInt()).isEqualTo(1);
    }
}

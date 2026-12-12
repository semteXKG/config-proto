package com.example.configproto.engine;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class MergePatchTest {

    @Test
    void mergesObjectsAndMarksDeletesWithExplicitNull() {
        var target = Json.parse("{\"a\":1,\"b\":{\"c\":2,\"d\":3},\"l\":[1,2]}");
        var patch = Json.parse("{\"a\":null,\"b\":{\"c\":5},\"l\":[9],\"n\":\"neu\"}");

        assertThat(MergePatch.applyMarkingDeletes(target, patch)).isEqualTo(Json.parse(
                "{\"a\":null,\"b\":{\"c\":5,\"d\":3},\"l\":[9],\"n\":\"neu\"}"));
        assertThat(target).isEqualTo(Json.parse("{\"a\":1,\"b\":{\"c\":2,\"d\":3},\"l\":[1,2]}"));
    }
}

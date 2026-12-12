package com.example.configproto.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class JsonDiffTest {

    private static List<String> diff(String a, String b) {
        return JsonDiff.diff(Json.parse(a), Json.parse(b)).stream().map(Op::toString).toList();
    }

    @Test
    void identicalDocumentsHaveNoOps() {
        assertThat(diff("{\"a\":1,\"b\":{\"c\":[1,2]}}", "{\"b\":{\"c\":[1,2]},\"a\":1}")).isEmpty();
    }

    @Test
    void numbersCompareByValue() {
        assertThat(diff("{\"a\":1}", "{\"a\":1.0}")).isEmpty();
    }

    @Test
    void objectsAreDiffedRecursivelyOverTheUnionOfKeys() {
        assertThat(diff("{\"a\":1,\"o\":{\"x\":1,\"y\":2}}", "{\"o\":{\"x\":1,\"z\":3},\"b\":true}"))
                .containsExactly(
                        "DEL a: 1 -> <fehlt>",
                        "DEL o.y: 2 -> <fehlt>",
                        "SET o.z: <fehlt> -> 3",
                        "SET b: <fehlt> -> true");
    }

    @Test
    void arraysWithIdsAreDiffedPerElement() {
        assertThat(diff(
                "{\"l\":[{\"id\":\"a\",\"v\":1},{\"id\":\"b\",\"v\":2}]}",
                "{\"l\":[{\"id\":\"b\",\"v\":3},{\"id\":\"c\",\"v\":4}]}"))
                .containsExactly(
                        "DEL l[id=a]: {\"id\":\"a\",\"v\":1} -> <fehlt>",
                        "SET l[id=b].v: 2 -> 3",
                        "SET l[id=c]: <fehlt> -> {\"id\":\"c\",\"v\":4}");
    }

    @Test
    void reorderingElementsWithIdsIsNotAChange() {
        assertThat(diff("{\"l\":[{\"id\":\"a\"},{\"id\":\"b\"}]}", "{\"l\":[{\"id\":\"b\"},{\"id\":\"a\"}]}"))
                .isEmpty();
    }

    @Test
    void arraysWithoutIdsAreAtomic() {
        assertThat(diff("{\"l\":[1,2,3]}", "{\"l\":[1,2,4]}")).containsExactly("SET l: [1,2,3] -> [1,2,4]");
    }

    @Test
    void docPathParsesItsOwnFormat() {
        DocPath p = DocPath.ROOT.field("labels").id("l2").field("value");
        assertThat(p.toString()).isEqualTo("labels[id=l2].value");
        assertThat(DocPath.parse(p.toString())).isEqualTo(p);
    }
}

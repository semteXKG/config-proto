package com.example.configproto.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.configproto.engine.ConflictPolicy;
import com.example.configproto.engine.Json;
import com.example.configproto.engine.SchemaDefinitionException;
import com.example.configproto.engine.SchemaRegistry;
import com.example.configproto.engine.VersionGoneException;
import com.example.configproto.engine.VersionLifecycle;
import com.example.configproto.engine.VersionPolicy;
import com.example.configproto.engine.VersionStatus;
import com.example.configproto.engine.WritePipeline;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Eine neue Version darf einer alten kein Pflichtfeld wegnehmen, ohne dass es einen Ersatzwert gibt oder die alte mit
 * {@code supportedFrom} abgeschaltet wird.
 */
class SupportedFromTest {

    private static final String V1 = """
            {"version":1,"fields":[{"name":"name","type":"string","required":true},{"name":"x","type":"int"}]}""";
    private static final String REMOVE_NAME = "{\"version\":2,\"major\":true,\"removes\":[\"name\"]";

    private static SchemaRegistry registry(String... definitions) {
        return new SchemaRegistry(SchemaJson.toVersions(Stream.of(definitions)
                .map(d -> SchemaJson.parse(d.getBytes(StandardCharsets.UTF_8))).toList()), List.of());
    }

    private static void assertRejected(String message, String... definitions) {
        assertThatThrownBy(() -> registry(definitions)).isInstanceOfSatisfying(SchemaDefinitionException.class,
                e -> assertThat(e.errors()).singleElement().asString().contains(message));
    }

    @Test
    void removingARequiredFieldNeedsADecision() {
        assertRejected("v2: 'name' ist in v1 Pflicht", V1, REMOVE_NAME + "}");
        assertRejected("\"supportedFrom\": 2", V1, REMOVE_NAME + "}");
        assertRejected("migration.down", V1, REMOVE_NAME + "}");
    }

    @Test
    void aReplacementValueKeepsOldClientsWorking() {
        SchemaRegistry r = registry(V1, REMOVE_NAME
                + ",\"migration\":{\"down\":[{\"set\":\"name\",\"expr\":\"'entfallen'\"}]}}");

        assertThat(r.supportedFrom()).isEqualTo(1);
        assertThat(new WritePipeline(r).write(Json.parse("{\"x\":1}"), null,
                Json.parse("{\"name\":\"entfallen\",\"x\":2}"), 1, ConflictPolicy.REJECT).document())
                .isEqualTo(Json.parse("{\"x\":2}"));
    }

    @Test
    void cuttingOffOldVersionsMakesThemGone() {
        SchemaRegistry r = registry(V1, REMOVE_NAME + ",\"supportedFrom\":2}");
        assertThat(r.supportedFrom()).isEqualTo(2);

        // gilt auch, wenn die Betriebskonfiguration die Version noch milder einstuft
        for (Map<Integer, VersionPolicy> policies : List.of(Map.<Integer, VersionPolicy>of(),
                Map.of(1, new VersionPolicy(VersionStatus.DEPRECATED, null, null)))) {
            VersionLifecycle lifecycle = new VersionLifecycle(r, policies);
            assertThat(lifecycle.policy(1).status()).isEqualTo(VersionStatus.GONE);
            assertThatThrownBy(() -> lifecycle.checkReadable(1)).isInstanceOf(VersionGoneException.class);
            assertThatThrownBy(() -> lifecycle.checkWritable(1)).isInstanceOf(VersionGoneException.class);
            assertThat(lifecycle.policy(2).status()).isEqualTo(VersionStatus.SUPPORTED);
        }
    }

    @Test
    void onlyVersionsThatLoseTheFieldMustGo() {
        // Pflicht ist name nur in v1; v2 hat daraus ein optionales title gemacht, das in v3 entfällt.
        String v2 = """
                {"version":2,"fields":[{"name":"title","type":"string","replaces":["name"],"down":"map"}]}""";
        String v3 = "{\"version\":3,\"major\":true,\"removes\":[\"title\"]";
        assertRejected("v3: 'name' ist in v1 Pflicht", V1, v2, v3 + "}");
        assertRejected("\"supportedFrom\": 2", V1, v2, v3 + "}");
        assertThatCode(() -> registry(V1, v2, v3 + ",\"supportedFrom\":2}")).doesNotThrowAnyException();
        assertRejected("v3: 'name' ist in v1 Pflicht", V1, v2, v3 + ",\"supportedFrom\":1}");
    }

    @Test
    void severalVersionsAreReportedAsOneErrorPerField() {
        String v2 = "{\"version\":2,\"fields\":[]}";
        String v3 = "{\"version\":3,\"major\":true,\"removes\":[\"name\"]}";
        assertRejected("\"supportedFrom\": 3", V1, v2, v3);
    }

    @Test
    void fieldsThatStayReadableNeedNoDecision() {
        // optional
        registry(V1, "{\"version\":2,\"major\":true,\"removes\":[\"x\"]}");
        // umbenannt
        registry(V1, "{\"version\":2,\"fields\":[{\"name\":\"title\",\"type\":\"string\",\"replaces\":[\"name\"],\"down\":\"map\"}]}");
        // Pflicht mit Default: alte Clients sehen den Default
        registry("{\"version\":1,\"fields\":[{\"name\":\"name\",\"type\":\"string\",\"required\":true,\"default\":\"d\"}]}",
                REMOVE_NAME + "}");
    }

    @Test
    void supportedFromMustMakeSense() {
        assertRejected("supportedFrom", V1, "{\"version\":2,\"major\":true,\"supportedFrom\":3}");
        assertRejected("supportedFrom", V1, "{\"version\":2,\"major\":true,\"supportedFrom\":0}");
        assertRejected("supportedFrom", V1, "{\"version\":2,\"major\":true,\"supportedFrom\":\"2\"}");
        assertRejected("Major", V1, "{\"version\":2,\"supportedFrom\":2}");
        assertRejected("v1 ist seit v2 abgeschaltet", V1, "{\"version\":2,\"major\":true,\"supportedFrom\":2}",
                "{\"version\":3,\"major\":true,\"supportedFrom\":1}");
    }

    @Test
    void theLimitStaysInLaterVersions() {
        SchemaRegistry r = registry(V1, "{\"version\":2,\"major\":true,\"supportedFrom\":2}", "{\"version\":3}");
        assertThat(r.supportedFrom()).isEqualTo(2);
        assertThat((JsonNode) r.toVersion(Json.parse("{\"name\":\"n\"}"), 1)).isEqualTo(Json.parse("{\"name\":\"n\"}"));
    }
}

package com.example.configproto.schema;

import static com.example.configproto.engine.ConflictPolicy.CLIENT_WINS;
import static com.example.configproto.engine.ConflictPolicy.REJECT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.configproto.engine.Json;
import com.example.configproto.engine.SchemaDefinitionException;
import com.example.configproto.engine.SchemaRegistry;
import com.example.configproto.engine.UnprocessableException;
import com.example.configproto.engine.WritePipeline;
import com.example.configproto.engine.WriteResult;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Enum-Werte, die eine ältere Version nicht kennt, sieht sie als {@code UNKNOWN_MIGRATION}. Schickt ein Client das
 * zurück, bleibt das Feld unberührt.
 */
class UnknownEnumValueTest {

    private static final String V1 = """
            {"version":1,"fields":[{"name":"name","type":"string"},
              {"name":"mode","type":{"enum":["fast","safe"]},"required":true}]}""";
    private static final String V2 = """
            {"version":2,"fields":[{"name":"mode","type":{"enum":["fast","safe","eco","turbo"]}}]}""";

    private static final WritePipeline P = pipeline(V1, V2);
    private static final String ECO = "{\"name\":\"a\",\"mode\":\"eco\"}";

    private static WritePipeline pipeline(String... definitions) {
        return new WritePipeline(new SchemaRegistry(SchemaJson.toVersions(Stream.of(definitions)
                .map(d -> SchemaJson.parse(d.getBytes(StandardCharsets.UTF_8))).toList()), List.of()));
    }

    private static WriteResult write(WritePipeline p, String stored, String revision, String body, int k) {
        return p.write(stored == null ? null : Json.parse(stored), revision == null ? null : Json.parse(revision),
                Json.parse(body), k, REJECT);
    }

    private static void assertWrite(String stored, String body, String expected) {
        assertThat(write(P, stored, null, body, 1).document()).isEqualTo(Json.parse(expected));
    }

    private static void assertRejected(String message, String... definitions) {
        assertThatThrownBy(() -> pipeline(definitions)).isInstanceOfSatisfying(SchemaDefinitionException.class,
                e -> assertThat(e.errors()).anySatisfy(error -> assertThat(error).contains(message)));
    }

    private static void assertRefused(String message, String stored, String body, int k) {
        assertThatThrownBy(() -> write(P, stored, null, body, k))
                .isInstanceOf(UnprocessableException.class).hasMessageContaining(message);
    }

    @Test
    void oldClientsSeeThatTheyDoNotKnowTheValue() {
        assertThat((JsonNode) P.view(Json.parse(ECO), 1)).isEqualTo(Json.parse("{\"name\":\"a\",\"mode\":\"UNKNOWN_MIGRATION\"}"));
        assertThat((JsonNode) P.view(Json.parse(ECO), 2)).isEqualTo(Json.parse(ECO));
        assertThat(P.view(Json.parse("{\"mode\":\"safe\"}"), 1).get("mode").asText()).isEqualTo("safe");
    }

    @Test
    void sendingItBackLeavesTheFieldAlone() {
        assertThat(write(P, ECO, null, "{\"name\":\"a\",\"mode\":\"UNKNOWN_MIGRATION\"}", 1).noOp()).isTrue();
        assertWrite(ECO, "{\"name\":\"b\",\"mode\":\"UNKNOWN_MIGRATION\"}", "{\"name\":\"b\",\"mode\":\"eco\"}");
        assertWrite(ECO, "{\"name\":\"b\"}", "{\"name\":\"b\",\"mode\":\"eco\"}");
    }

    /** Gelesen bei eco, gespeichert erst, nachdem jemand anders den Wert geändert hat. */
    @Test
    void sendingItBackLateDoesNotUndoANewerValue() {
        for (String newer : List.of("fast", "turbo")) {
            String stored = "{\"name\":\"a\",\"mode\":\"" + newer + "\"}";
            String body = "{\"name\":\"b\",\"mode\":\"UNKNOWN_MIGRATION\"}";
            String expected = "{\"name\":\"b\",\"mode\":\"" + newer + "\"}";
            assertWrite(stored, body, expected);
            assertThat(write(P, stored, ECO, body, 1).document()).isEqualTo(Json.parse(expected)); // mit If-Match
        }
    }

    @Test
    void everyKnownValueCanBeChosenDeliberately() {
        for (String chosen : List.of("fast", "safe")) {
            assertWrite(ECO, "{\"name\":\"a\",\"mode\":\"" + chosen + "\"}", "{\"name\":\"a\",\"mode\":\"" + chosen + "\"}");
        }
    }

    @Test
    void theSchemaCanStillForbidReplacingIt() {
        WritePipeline p = pipeline(V1, V2.replace("\"turbo\"]}", "\"turbo\"]},\"enumOverwritableFromOlder\":false"));
        assertThatThrownBy(() -> write(p, ECO, null, "{\"mode\":\"fast\"}", 1))
                .isInstanceOf(UnprocessableException.class).hasMessageContaining("enumOverwritableFromOlder");
        assertThat(write(p, ECO, null, "{\"name\":\"b\",\"mode\":\"UNKNOWN_MIGRATION\"}", 1).document().get("mode").asText())
                .isEqualTo("eco");
    }

    @Test
    void itIsNeverStored() {
        assertRefused("Pflichtfeld fehlt", null, "{\"mode\":\"UNKNOWN_MIGRATION\"}", 1);
        assertRefused("Pflichtfeld fehlt", null, "{\"mode\":\"UNKNOWN_MIGRATION\"}", 2);
        // auch die neueste Version kann damit nichts überschreiben
        assertThat(write(P, ECO, null, "{\"mode\":\"UNKNOWN_MIGRATION\"}", 2).noOp()).isTrue();

        WritePipeline optional = pipeline("""
                {"version":1,"fields":[{"name":"a","type":{"enum":["x","y"]}},{"name":"b","type":{"enum":["x"]},"default":"x"}]}""");
        assertThat(write(optional, null, null, "{\"a\":\"UNKNOWN_MIGRATION\",\"b\":\"UNKNOWN_MIGRATION\"}", 1).document())
                .isEqualTo(write(optional, null, null, "{}", 1).document());
    }

    @Test
    void anExplicitMappingStillWins() {
        WritePipeline p = pipeline(V1, V2.replace("\"turbo\"]}", "\"turbo\"]},\"enumDownMapping\":{\"turbo\":\"fast\"}"));
        assertThat(p.view(Json.parse("{\"mode\":\"turbo\"}"), 1).get("mode").asText()).isEqualTo("fast");
        assertThat(p.view(Json.parse("{\"mode\":\"eco\"}"), 1).get("mode").asText()).isEqualTo("UNKNOWN_MIGRATION");
        pipeline(V1, V2.replace("\"turbo\"]}", "\"turbo\"]},\"enumDownMapping\":{\"turbo\":\"UNKNOWN_MIGRATION\"}"));
    }

    @Test
    void itPassesThroughSeveralVersionsAndRenames() {
        String v3 = """
                {"version":3,"fields":[{"name":"profile","type":{"enum":["FAST","SAFE","ECO","TURBO","MAX"]},"required":true,
                  "replaces":["mode"],"down":"map",
                  "enumDownMapping":{"FAST":"fast","SAFE":"safe","ECO":"eco","TURBO":"turbo"}}]}""";
        WritePipeline p = pipeline(V1, V2, v3);
        for (String value : List.of("ECO", "MAX")) {
            String stored = "{\"name\":\"a\",\"profile\":\"" + value + "\"}";
            assertThat(p.view(Json.parse(stored), 1).get("mode").asText()).isEqualTo("UNKNOWN_MIGRATION");
            assertThat(write(p, stored, null, "{\"name\":\"b\",\"mode\":\"UNKNOWN_MIGRATION\"}", 1).document())
                    .isEqualTo(Json.parse("{\"name\":\"b\",\"profile\":\"" + value + "\"}"));
            assertThat(write(p, stored, null, "{\"mode\":\"safe\"}", 1).document().get("profile").asText()).isEqualTo("SAFE");
        }
        assertThat(p.view(Json.parse("{\"profile\":\"MAX\"}"), 2).get("mode").asText()).isEqualTo("UNKNOWN_MIGRATION");
    }

    @Test
    void migrationStepsCanUseItToo() {
        String steps = """
                {"version":2,"major":true,"fields":[{"name":"mode","type":{"enum":["fast","safe","eco"]},"down":"lossy"}],
                 "migration":{"up":[%s],"down":[%s]}}""";
        String template = "{\"set\":\"mode\",\"template\":\"{mode}\"}";
        String expr = "{\"set\":\"mode\",\"expr\":\"mode = 'eco' ? 'UNKNOWN_MIGRATION' : mode\"}";
        for (WritePipeline p : List.of(pipeline(V1, steps.formatted(template, template)), pipeline(V1, steps.formatted(expr, expr)))) {
            assertThat(p.view(Json.parse(ECO), 1).get("mode").asText()).isEqualTo("UNKNOWN_MIGRATION");
            assertThat(write(p, ECO, null, "{\"name\":\"b\",\"mode\":\"UNKNOWN_MIGRATION\"}", 1).document())
                    .isEqualTo(Json.parse("{\"name\":\"b\",\"mode\":\"eco\"}"));
        }
    }

    /** Der Text wurde aus UNKNOWN_MIGRATION neu berechnet, das darf nicht gespeichert werden. */
    @Test
    void itDoesNotLeakIntoDerivedText() {
        WritePipeline p = pipeline(V1, V2, """
                {"version":3,"fields":[{"name":"title","type":"string","derived":"{name} ({mode})"}]}""");
        for (String stored : List.of(ECO, "{\"name\":\"a\",\"mode\":\"eco\",\"title\":\"a (eco)\"}")) {
            assertThatThrownBy(() -> write(p, stored, null, "{\"name\":\"b\",\"mode\":\"UNKNOWN_MIGRATION\"}", 1))
                    .isInstanceOf(UnprocessableException.class);
        }
    }

    /** Auch wenn bei Konflikten der Client gewinnt. */
    @Test
    void itDoesNotLeakIntoDerivedTextThroughAConflict() {
        WritePipeline p = pipeline(V1, V2, """
                {"version":3,"fields":[{"name":"title","type":"string","derived":"{name} ({mode})"}]}""");
        JsonNode revision = Json.parse("{\"name\":\"a\",\"mode\":\"eco\",\"title\":\"a (eco)\"}");
        JsonNode stored = Json.parse("{\"name\":\"a\",\"mode\":\"eco\",\"title\":\"eigener Titel\"}");
        assertThatThrownBy(() -> p.write(stored, revision,
                Json.parse("{\"name\":\"b\",\"mode\":\"UNKNOWN_MIGRATION\"}"), 1, CLIENT_WINS))
                .isInstanceOf(UnprocessableException.class);
        // Derselbe Text, vom Client selbst geschrieben, ist ein gewöhnlicher Wert.
        assertThat(p.write(stored, revision, Json.parse("{\"title\":\"UNKNOWN_MIGRATION\"}"), 3, CLIENT_WINS)
                .document().get("title").asText()).isEqualTo("UNKNOWN_MIGRATION");
    }

    @Test
    void theNameIsReserved() {
        assertRejected("reserviert", "{\"version\":1,\"fields\":[{\"name\":\"m\",\"type\":{\"enum\":[\"a\",\"UNKNOWN_MIGRATION\"]}}]}");
        assertRejected("reserviert", """
                {"version":1,"fields":[{"name":"l","type":{"array":{"object":[
                  {"name":"m","type":{"enum":["UNKNOWN_MIGRATION"]}}]}}}]}""");
        assertRejected("default",
                "{\"version\":1,\"fields\":[{\"name\":\"m\",\"type\":{\"enum\":[\"a\"]},\"default\":\"UNKNOWN_MIGRATION\"}]}");
    }

    /** Ohne Pflicht zum Mapping fiele ein Tippfehler sonst nicht mehr auf. */
    @Test
    void mappingsForValuesThatDoNotExistAreErrors() {
        String mapped = V2.replace("\"turbo\"]}", "\"turbo\"]},%s");
        assertRejected("'ecco'", V1, mapped.formatted("\"enumDownMapping\":{\"ecco\":\"safe\"}"));
        assertRejected("'saef'", V1, mapped.formatted("\"enumDownMapping\":{\"eco\":\"saef\"}"));
        assertRejected("'fsat'", V1, mapped.formatted("\"enumUpMapping\":{\"fsat\":\"fast\"}"));
    }

    /** fast käme als UNKNOWN_MIGRATION zurück, obwohl der alte Client den Wert kennt. */
    @Test
    void aKnownValueMustComeBackAsItself() {
        assertRejected("'fast'", V1, """
                {"version":2,"fields":[{"name":"profile","type":{"enum":["FAST","SAFE"]},"required":true,"replaces":["mode"],
                  "down":"map","enumDownMapping":{"SAFE":"safe"},"enumUpMapping":{"fast":"FAST"}}]}""");
    }

    @Test
    void insideObjectsAndListsTheValueIsNotAccepted() {
        WritePipeline p = pipeline("""
                {"version":1,"fields":[{"name":"o","type":{"object":[{"name":"m","type":{"enum":["a"]}}]}}]}""");
        assertThatThrownBy(() -> write(p, "{\"o\":{\"m\":\"a\"}}", null, "{\"o\":{\"m\":\"UNKNOWN_MIGRATION\"}}", 1))
                .isInstanceOf(UnprocessableException.class).hasMessageContaining("o.m");
    }
}

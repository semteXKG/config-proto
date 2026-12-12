package com.example.configproto.schema;

import static com.example.configproto.engine.ConflictPolicy.REJECT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.configproto.engine.Json;
import com.example.configproto.engine.MigrationException;
import com.example.configproto.engine.SchemaDefinitionException;
import com.example.configproto.engine.SchemaRegistry;
import com.example.configproto.engine.UnprocessableException;
import com.example.configproto.engine.WritePipeline;
import com.example.configproto.engine.WriteResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Schritt {@code set} mit {@code expr}: freie Berechnung als JSONata-Ausdruck. */
class SchemaJsonExpressionTest {

    private static final String V1 = """
            {"version":1,"fields":[
              {"name":"timeoutMs","type":"int"},
              {"name":"retries","type":"int"},
              {"name":"port","type":"int"},
              {"name":"mode","type":{"enum":["fast","safe"]}},
              {"name":"labels","type":{"array":{"object":[
                {"name":"id","type":"string"},{"name":"key","type":"string"}]}}}]}""";

    private static final String SPEED = """
            {"version":2,"major":true,
             "fields":[{"name":"speed","type":{"enum":["fast","normal","slow"]},
                        "replaces":["timeoutMs"],"down":"lossy"}],
             "migration":{
               "up":[{"set":"speed","expr":"timeoutMs <= 1000 ? 'fast' : timeoutMs <= 10000 ? 'normal' : timeoutMs ? 'slow'"}],
               "down":[{"set":"timeoutMs","expr":"$lookup({'fast': 1000, 'normal': 10000, 'slow': 60000}, speed)"}]}}""";

    private static final String COLORS = """
            {"version":2,"major":true,
             "fields":[{"name":"labels","down":"lossy","type":{"array":{"object":[
                {"name":"id","type":"string"},{"name":"key","type":"string"},{"name":"color","type":"string"}]}}}],
             "migration":{
               "up":[{"set":"labels","expr":"[labels.{'id': id, 'key': key, 'color': key = 'alarm' ? 'red' : 'grey'}]"}],
               "down":[{"set":"labels","expr":"[labels.{'id': id, 'key': key}]"}]}}""";

    private static SchemaRegistry registry(String v2) {
        return new SchemaRegistry(SchemaJson.toVersions(Stream.of(V1, v2)
                .map(d -> SchemaJson.parse(d.getBytes(StandardCharsets.UTF_8))).toList()), List.of());
    }

    private static JsonNode up(String v2, String doc) {
        return registry(v2).toLatest(Json.parse(doc), 1);
    }

    private static JsonNode down(String v2, String doc) {
        return registry(v2).toVersion(Json.parse(doc), 1);
    }

    private static WriteResult write(String v2, String stored, String written) {
        return new WritePipeline(registry(v2)).write(Json.parse(stored), null, Json.parse(written), 1, REJECT);
    }

    /** Neues Feld {@code x}, das nur hinzukommt. */
    private static String added(String type, String expr) {
        ObjectNode definition = Json.object().put("version", 2);
        definition.putArray("fields").addObject().put("name", "x").set("type", Json.parse(type));
        definition.putObject("migration").putArray("up").addObject().put("set", "x").put("expr", expr);
        return definition.toString();
    }

    private static void assertRejected(String message, String v2) {
        assertThatThrownBy(() -> registry(v2)).isInstanceOfSatisfying(SchemaDefinitionException.class,
                e -> assertThat(e.errors()).anySatisfy(error -> assertThat(error).contains(message)));
    }

    private static void assertFails(String message, String v2, String doc) {
        assertThatThrownBy(() -> up(v2, doc)).isInstanceOf(MigrationException.class)
                .hasMessageContaining("x").hasMessageContaining(message);
    }

    @Test
    void conditions() {
        assertThat(up(SPEED, "{\"timeoutMs\":500}")).isEqualTo(Json.parse("{\"speed\":\"fast\"}"));
        assertThat(up(SPEED, "{\"timeoutMs\":30000,\"port\":1}")).isEqualTo(Json.parse("{\"port\":1,\"speed\":\"slow\"}"));
        assertThat(up(SPEED, "{}")).isEqualTo(Json.object());
        assertThat(down(SPEED, "{\"speed\":\"normal\"}")).isEqualTo(Json.parse("{\"timeoutMs\":10000}"));
    }

    @Test
    void calculatesWithSeveralFieldsAndReturnsWholeNumbers() {
        String total = added("\"int\"", "timeoutMs * 1.5 * (retries + 1)");

        assertThat(up(total, "{\"timeoutMs\":1000,\"retries\":1}").get("x")).isEqualTo(Json.parse("3000"));
        assertThat(up(total, "{\"timeoutMs\":1000}").has("x")).isFalse();
        assertThat(down(total, "{\"timeoutMs\":1000,\"x\":7}")).isEqualTo(Json.parse("{\"timeoutMs\":1000}"));
    }

    @Test
    void changesObjectsInsideLists() {
        assertThat(up(COLORS, "{\"labels\":[{\"id\":\"a\",\"key\":\"alarm\"},{\"id\":\"b\",\"key\":\"zone\"}]}"))
                .isEqualTo(Json.parse("{\"labels\":[{\"id\":\"a\",\"key\":\"alarm\",\"color\":\"red\"},"
                        + "{\"id\":\"b\",\"key\":\"zone\",\"color\":\"grey\"}]}"));
        assertThat(down(COLORS, "{\"labels\":[{\"id\":\"a\",\"key\":\"alarm\",\"color\":\"red\"}]}"))
                .isEqualTo(Json.parse("{\"labels\":[{\"id\":\"a\",\"key\":\"alarm\"}]}"));
        assertThat(up(COLORS, "{\"labels\":[]}")).isEqualTo(Json.parse("{\"labels\":[]}"));
    }

    @Test
    void aSingleResultStillFillsAList() {
        // JSONata macht aus einer Folge mit einem Element das Element selbst
        String keys = added("{\"array\":\"string\"}", "labels.key");

        assertThat(up(keys, "{\"labels\":[{\"id\":\"a\",\"key\":\"zone\"}]}").get("x")).isEqualTo(Json.parse("[\"zone\"]"));
    }

    @Test
    void oldClientsKeepWhatTheyCannotSee() {
        String stored = "{\"labels\":[{\"id\":\"a\",\"key\":\"zone\",\"color\":\"blue\"}]}";

        assertThat(write(COLORS, stored, "{\"labels\":[{\"id\":\"a\",\"key\":\"owner\"}]}").document())
                .isEqualTo(Json.parse("{\"labels\":[{\"id\":\"a\",\"key\":\"owner\",\"color\":\"blue\"}]}"));
        assertThat(write(COLORS, stored, "{\"port\":1}").document().get("labels"))
                .isEqualTo(Json.parse(stored).get("labels"));
        assertThatThrownBy(() -> write(COLORS, stored, "{\"labels\":[]}")).isInstanceOf(UnprocessableException.class);
    }

    @Test
    void valuesThatDoNotSurviveTheRoundTripAreStillRefused() {
        assertThat(write(SPEED, "{\"speed\":\"slow\"}", "{\"timeoutMs\":1000}").document())
                .isEqualTo(Json.parse("{\"speed\":\"fast\"}"));
        assertThatThrownBy(() -> write(SPEED, "{\"speed\":\"slow\"}", "{\"timeoutMs\":500}"))
                .isInstanceOf(UnprocessableException.class).hasMessageContaining("timeoutMs");
    }

    @Test
    void enumsCanBeComputedInsteadOfMapped() {
        String mode = """
                {"version":2,"fields":[{"name":"mode","type":{"enum":["fast","safe","eco"]},"down":"map"}],
                 "migration":{"up":[{"set":"mode","expr":"mode"}],
                              "down":[{"set":"mode","expr":"mode = 'eco' ? 'safe' : mode"}]}}""";

        assertThat(up(mode, "{\"mode\":\"fast\"}")).isEqualTo(Json.parse("{\"mode\":\"fast\"}"));
        assertThat(down(mode, "{\"mode\":\"eco\"}")).isEqualTo(Json.parse("{\"mode\":\"safe\"}"));
    }

    @Test
    void wrongResultsAndFailingExpressionsAreErrors() {
        assertFails("Ganzzahl", added("\"int\"", "timeoutMs / 1000"), "{\"timeoutMs\":1500}");
        assertFails("String", added("\"string\"", "timeoutMs"), "{\"timeoutMs\":1500}");
        assertFails("erlaubte Werte", added("{\"enum\":[\"a\"]}", "mode"), "{\"mode\":\"fast\"}");
        assertFails("zu klein", added("\"int\"", "port < 10 ? $error('zu klein') : port"), "{\"port\":1}");
        assertFails("", added("\"int\"", "function($a){$a}"), "{}");
        assertFails("", added("\"int\"", "($f := function($n){$f($n + 1) + 1}; $f(1))"), "{}");
    }

    @Test
    void theInputStaysUntouched() {
        JsonNode doc = Json.parse("{\"labels\":[{\"id\":\"a\",\"key\":\"zone\"}]}");
        JsonNode before = doc.deepCopy();

        registry(COLORS).toLatest(doc, 1);

        assertThat(doc).isEqualTo(before);
    }

    @Test
    void mistakesAreFoundWhenTheSchemaIsLoaded() {
        assertRejected("timeoutMS", added("\"int\"", "timeoutMS * 2"));
        assertRejected("expr", added("\"int\"", "timeoutMs *"));
        for (String impure : List.of("$now()", "$millis()", "$random()", "$shuffle([1,2])")) {
            assertRejected("jedes Mal", added("\"string\"", impure));
        }
        assertRejected("entweder template oder expr", """
                {"version":2,"fields":[{"name":"x","type":"string"}],
                 "migration":{"up":[{"set":"x","template":"a","expr":"'a'"}]}}""");
        assertRejected("migration.down", """
                {"version":2,"fields":[{"name":"port","type":"string","down":"map"}],
                 "migration":{"up":[{"set":"port","expr":"$string(port)"}]}}""");
    }
}

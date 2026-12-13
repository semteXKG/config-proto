package com.example.configproto.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.configproto.engine.ConflictPolicy;
import com.example.configproto.engine.FieldDeclaration;
import com.example.configproto.engine.Json;
import com.example.configproto.engine.SchemaDefinitionException;
import com.example.configproto.engine.SchemaRegistry;
import com.example.configproto.engine.SchemaVersion;
import com.example.configproto.engine.UnprocessableException;
import com.example.configproto.engine.WritePipeline;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** JSON-Format der Schema-Versionen: jede Version nennt nur, was sich ändert. */
class SchemaJsonTest {

    private static final String V1 = """
            {"version":1,"fields":[
              {"name":"name","type":"string","required":true},
              {"name":"host","type":"string"},
              {"name":"port","type":"int"},
              {"name":"mode","type":{"enum":["fast","safe"]}}]}""";

    private static ObjectNode parse(String json) {
        return SchemaJson.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    private static List<SchemaVersion> versions(String... definitions) {
        return SchemaJson.toVersions(Stream.of(definitions).map(SchemaJsonTest::parse).toList());
    }

    private static SchemaRegistry registry(String... definitions) {
        return new SchemaRegistry(versions(definitions), List.of());
    }

    private static List<String> names(SchemaVersion v) {
        return v.fields().stream().map(FieldDeclaration::name).toList();
    }

    private static void assertRejected(String message, String... definitions) {
        assertThatThrownBy(() -> registry(definitions)).isInstanceOfSatisfying(SchemaDefinitionException.class,
                e -> assertThat(e.errors()).anySatisfy(error -> assertThat(error).contains(message)));
    }

    private static void assertV2Rejected(String message, String v2Content) {
        assertRejected(message, V1, "{\"version\":2,\"major\":true," + v2Content + "}");
    }

    @Test
    void unmentionedFieldsCarryOverAndReplacementsTakeTheirPlace() {
        List<SchemaVersion> v = versions("""
                {"version":2,"major":true,"removes":["port"],"fields":[
                  {"name":"zone","type":"string"},
                  {"name":"server","type":"string","replaces":["host"],"down":"map"}]}""", V1);

        assertThat(names(v.get(0))).containsExactly("name", "host", "port", "mode");
        assertThat(names(v.get(1))).containsExactly("name", "server", "mode", "zone");
        assertThat(v.get(1).field("name").orElseThrow().since()).isEqualTo(1);
        assertThat(v.get(1).field("server").orElseThrow().since()).isEqualTo(2);
    }

    @Test
    void aRedeclaredFieldKeepsEverythingItDoesNotMention() {
        SchemaRegistry r = registry(V1, """
                {"version":2,"fields":[{"name":"profile","type":{"enum":["PERF","SAFE"]},"replaces":["mode"],
                  "down":"map","enumDownMapping":{"PERF":"fast","SAFE":"safe"},"default":"SAFE"}]}""", """
                {"version":3,"fields":[{"name":"profile","type":{"enum":["PERF","SAFE","ECO"]},
                  "enumDownMapping":{"ECO":"SAFE"},"enumOverwritableFromOlder":false}]}""");

        FieldDeclaration profile = r.latest().field("profile").orElseThrow();
        assertThat(profile.since()).isEqualTo(2);
        assertThat(profile.replaces()).containsExactly("mode");
        assertThat(profile.enumDownMapping()).containsOnlyKeys("ECO");
        assertThat((JsonNode) new WritePipeline(r).view(Json.parse("{\"name\":\"x\"}"), 3))
                .isEqualTo(Json.parse("{\"name\":\"x\",\"profile\":\"SAFE\"}"));
        assertThat((JsonNode) r.toVersion(Json.parse("{\"profile\":\"ECO\"}"), 1))
                .isEqualTo(Json.parse("{\"mode\":\"safe\"}"));
    }

    @Test
    void nullRemovesAnInheritedAttribute() {
        SchemaRegistry r = registry("""
                {"version":1,"fields":[{"name":"n","type":"int","default":1}]}""", """
                {"version":2,"fields":[{"name":"n","default":null}]}""");

        assertThat((JsonNode) new WritePipeline(r).view(Json.object(), 2)).isEqualTo(Json.object());
    }

    @Test
    void oldClientsCanWriteThroughDerivedFields() {
        WritePipeline p = new WritePipeline(registry(V1, """
                {"version":2,"fields":[{"name":"title","type":"string","derived":"Gerät {name}"}]}"""));
        JsonNode stored = p.write(null, null, Json.parse("{\"name\":\"a\"}"), 1, ConflictPolicy.REJECT).document();
        assertThat(stored.get("title").asText()).isEqualTo("Gerät a");

        // noch abgeleitet: zieht mit. Selbst gesetzt: wird nicht still überschrieben.
        assertThat(p.write(stored, null, Json.parse("{\"name\":\"b\"}"), 1, ConflictPolicy.REJECT)
                .document().get("title").asText()).isEqualTo("Gerät b");
        JsonNode custom = Json.parse("{\"name\":\"a\",\"title\":\"Eigener Titel\"}");
        assertThatThrownBy(() -> p.write(custom, null, Json.parse("{\"name\":\"b\"}"), 1, ConflictPolicy.REJECT))
                .isInstanceOf(UnprocessableException.class);
    }

    @Test
    void removingAFieldMustBeExplicitAndMajor() {
        assertRejected("Major", V1, "{\"version\":2,\"removes\":[\"port\"]}");
        assertV2Rejected("gibtsnicht", "\"removes\":[\"gibtsnicht\"]");
        assertThat(names(registry(V1, "{\"version\":2,\"major\":true,\"removes\":[\"port\"]}").latest()))
                .containsExactly("name", "host", "mode");
    }

    @Test
    void typosAndWrongTypesAreErrorsAndReportedTogether() {
        assertThatThrownBy(() -> registry("""
                {"version":1,"feilds":[],"fields":[
                  {"name":"a","type":"strnig"},
                  {"name":"b","type":"int","requierd":true},
                  {"name":"c","type":"int","required":"ja"},
                  {"type":"int"},
                  {"name":"d.e","type":"int"},
                  {"name":"f","type":"int"},
                  {"name":"f","type":"int"}]}"""))
                .isInstanceOfSatisfying(SchemaDefinitionException.class, e -> assertThat(e.errors())
                        .anySatisfy(x -> assertThat(x).contains("feilds"))
                        .anySatisfy(x -> assertThat(x).contains("v1.a").contains("strnig"))
                        .anySatisfy(x -> assertThat(x).contains("v1.b").contains("requierd"))
                        .anySatisfy(x -> assertThat(x).contains("v1.c").contains("required"))
                        .anySatisfy(x -> assertThat(x).contains("fields[3]").contains("name"))
                        .anySatisfy(x -> assertThat(x).contains("d.e"))
                        .anySatisfy(x -> assertThat(x).contains("v1.f").contains("doppelt")));
    }

    @Test
    void invalidJsonIsADefinitionError() {
        for (String broken : List.of("{", "[]", "", "{\"version\":1,\"version\":2,\"fields\":[]}", "{} {}")) {
            assertThatThrownBy(() -> parse(broken)).as(broken).isInstanceOf(SchemaDefinitionException.class);
        }
    }

    @Test
    void versionsMustBeUniqueAndWithoutGaps() {
        assertRejected("doppelt", V1, V1);
        assertRejected("v2 fehlt", V1, "{\"version\":3,\"fields\":[]}");
        assertRejected("version", "{\"version\":\"1\",\"fields\":[]}");
        assertRejected("version", "{\"fields\":[]}");
    }

    @Test
    void defaultsAndEnumsMustMakeSense() {
        assertV2Rejected("default", "\"fields\":[{\"name\":\"n\",\"type\":\"int\",\"default\":\"viel\"}]");
        assertV2Rejected("enum", "\"fields\":[{\"name\":\"e\",\"type\":{\"enum\":[]}}]");
        assertV2Rejected("enum", "\"fields\":[{\"name\":\"e\",\"type\":{\"enum\":[\"a\",\"a\"]}}]");
        assertV2Rejected("enumDownMapping",
                "\"fields\":[{\"name\":\"n\",\"type\":\"int\",\"enumDownMapping\":{\"a\":\"b\"}}]");
        assertV2Rejected("derived",
                "\"fields\":[{\"name\":\"t\",\"type\":\"string\",\"default\":\"x\",\"derived\":\"{name}\"}]");
    }

    @Test
    void anOptionalFieldCannotBecomeRequiredWithoutADefault() {
        assertV2Rejected("Pflichtfeld", "\"fields\":[{\"name\":\"host\",\"required\":true}]");
        registry(V1, "{\"version\":2,\"fields\":[{\"name\":\"host\",\"required\":true,\"default\":\"localhost\"}]}");
    }

    private static final String TITLE = "\"fields\":[{\"name\":\"title\",\"type\":\"string\",\"required\":true,";

    @Test
    void aRequiredFieldStaysRequiredWhenItIsRenamed() {
        WritePipeline p = new WritePipeline(registry(V1,
                "{\"version\":2," + TITLE + "\"replaces\":[\"name\"],\"down\":\"map\"}]}"));

        JsonNode stored = p.write(null, null, Json.parse("{\"name\":\"a\"}"), 1, ConflictPolicy.REJECT).document();
        assertThat(stored).isEqualTo(Json.parse("{\"title\":\"a\"}"));
        stored = p.write(stored, null, Json.parse("{\"name\":\"b\"}"), 1, ConflictPolicy.REJECT).document();
        assertThat(stored).isEqualTo(Json.parse("{\"title\":\"b\"}"));
        assertThat((JsonNode) p.view(stored, 1)).isEqualTo(Json.parse("{\"name\":\"b\"}"));
        assertThatThrownBy(() -> p.write(null, null, Json.object(), 2, ConflictPolicy.REJECT))
                .isInstanceOf(UnprocessableException.class);
    }

    @Test
    void aRequiredEnumStaysRequiredWhenItIsReplaced() {
        registry("{\"version\":1,\"fields\":[{\"name\":\"mode\",\"type\":{\"enum\":[\"a\"]},\"required\":true}]}", """
                {"version":2,"fields":[{"name":"profile","type":{"enum":["A","B"]},"required":true,"replaces":["mode"],
                  "down":"map","enumDownMapping":{"A":"a","B":"a"},"enumUpMapping":{"a":"A"}}]}""");
    }

    /** Überall sonst könnte der Wert fehlen, und ältere Clients könnten nichts mehr anlegen. */
    @Test
    void aRenameIsNoWayAroundTheDefaultWhenTheOldValueMayBeMissing() {
        assertV2Rejected("creatableFromOlder", TITLE + "\"replaces\":[\"host\"],\"down\":\"map\"}]");
        assertV2Rejected("creatableFromOlder", TITLE + "\"replaces\":[\"name\"],\"down\":\"drop\"}]");
        // Der Default von v1 steht nicht im gespeicherten Dokument, title bliebe dort leer.
        assertRejected("creatableFromOlder",
                "{\"version\":1,\"fields\":[{\"name\":\"name\",\"type\":\"string\",\"required\":true,\"default\":\"d\"}]}",
                "{\"version\":2," + TITLE + "\"replaces\":[\"name\"],\"down\":\"map\"}]}");
    }

    @Test
    void templatesAndPatternsAreCheckedAgainstTheFields() {
        String url = "\"fields\":[{\"name\":\"url\",\"type\":\"string\",\"replaces\":[\"host\",\"port\"],";
        assertV2Rejected("downPattern", url + "\"derived\":\"{host}:{port}\",\"down\":\"lossy\"}]");
        assertV2Rejected("port", url
                + "\"derived\":\"{host}:{port}\",\"down\":\"lossy\",\"downPattern\":\"(?<host>.*)\"}]");
        assertV2Rejected("downPattern", url
                + "\"derived\":\"{host}:{port}\",\"down\":\"lossy\",\"downPattern\":\"(?<host>\"}]");
        assertV2Rejected("derived", url + "\"derived\":\"{host\",\"down\":\"lossy\"}]");
        assertV2Rejected("gibtsnicht",
                "\"fields\":[{\"name\":\"t\",\"type\":\"string\",\"derived\":\"{gibtsnicht}\"}]");
        assertV2Rejected("string", "\"fields\":[{\"name\":\"t\",\"type\":\"int\",\"derived\":\"{port}\"}]");
        assertRejected("ersten Version",
                "{\"version\":1,\"fields\":[{\"name\":\"t\",\"type\":\"string\",\"derived\":\"{t}\"}]}");
    }

    @Test
    void whatOnlyWorksForNewFieldsIsRejectedOnExistingOnes() {
        assertV2Rejected("neue", "\"fields\":[{\"name\":\"host\",\"replaces\":[\"port\"]}]");
        assertV2Rejected("neue", "\"fields\":[{\"name\":\"host\",\"derived\":\"{name}\"}]");
        assertV2Rejected("eigene Migration", "\"fields\":[{\"name\":\"port\",\"type\":\"string\"}]");
    }
}

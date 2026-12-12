package com.example.configproto.schema;

import static com.example.configproto.engine.ConflictPolicy.REJECT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.configproto.engine.Json;
import com.example.configproto.engine.SchemaDefinitionException;
import com.example.configproto.engine.SchemaRegistry;
import com.example.configproto.engine.UnprocessableException;
import com.example.configproto.engine.Violation;
import com.example.configproto.engine.WritePipeline;
import com.example.configproto.engine.WriteResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;

/** Block {@code migration}: Umrechnungen, die sich nicht aus einer Felddeklaration ergeben, als feste Schritte. */
class SchemaJsonMigrationTest {

    private static final String V1 = """
            {"version":1,"fields":[
              {"name":"fullName","type":"string"},
              {"name":"port","type":"int"},
              {"name":"timeoutS","type":"int"},
              {"name":"tags","type":{"array":"string"}},
              {"name":"mode","type":{"enum":["fast","safe"]}}]}""";

    private static final String SPLIT_NAME = """
            {"version":2,"major":true,
             "fields":[
               {"name":"firstName","type":"string","replaces":["fullName"],"down":"map"},
               {"name":"lastName","type":"string","replaces":["fullName"],"down":"map"}],
             "migration":{
               "up":[{"split":"fullName","pattern":"(?<firstName>\\\\S+)(?: (?<lastName>.+))?"}],
               "down":[{"set":"fullName","template":"{firstName}[ {lastName}]"}]}}""";

    private static final String PORT_AS_TEXT = """
            {"version":2,"fields":[{"name":"port","type":"string","down":"map"}],
             "migration":{"up":[{"set":"port","template":"{port}"}],"down":[{"set":"port","template":"{port}"}]}}""";

    private static final String MILLISECONDS = """
            {"version":2,"major":true,
             "fields":[{"name":"timeoutMs","type":"int","replaces":["timeoutS"],"down":"lossy"}],
             "migration":{"up":[{"scale":"timeoutS","to":"timeoutMs","factor":1000}],
                          "down":[{"scale":"timeoutMs","to":"timeoutS","divisor":1000}]}}""";

    private static SchemaRegistry registry(String... definitions) {
        return new SchemaRegistry(SchemaJson.toVersions(Stream.of(definitions)
                .map(d -> SchemaJson.parse(d.getBytes(StandardCharsets.UTF_8))).toList()), List.of());
    }

    private static JsonNode up(String v2, String doc) {
        return registry(V1, v2).toLatest(Json.parse(doc), 1);
    }

    private static JsonNode down(String v2, String doc) {
        return registry(V1, v2).toVersion(Json.parse(doc), 1);
    }

    private static WriteResult write(String v2, String stored, String written) {
        return new WritePipeline(registry(V1, v2)).write(Json.parse(stored), null, Json.parse(written), 1, REJECT);
    }

    private static void assertRefused(String path, String v2, String stored, String written) {
        assertThatThrownBy(() -> write(v2, stored, written)).isInstanceOfSatisfying(UnprocessableException.class,
                e -> assertThat(e.violations()).extracting(Violation::path).contains(path));
    }

    private static void assertRejected(String message, String v2) {
        assertThatThrownBy(() -> registry(V1, v2)).isInstanceOfSatisfying(SchemaDefinitionException.class,
                e -> assertThat(e.errors()).anySatisfy(error -> assertThat(error).contains(message)));
    }

    private static void assertMigrationRejected(String message, String fields, String migration) {
        assertRejected(message,
                "{\"version\":2,\"major\":true,\"fields\":[" + fields + "],\"migration\":{" + migration + "}}");
    }

    @Test
    void splitsOneFieldIntoSeveralAndBack() {
        assertThat(up(SPLIT_NAME, "{\"fullName\":\"Ada Lovelace\",\"port\":1}"))
                .isEqualTo(Json.parse("{\"port\":1,\"firstName\":\"Ada\",\"lastName\":\"Lovelace\"}"));
        assertThat(up(SPLIT_NAME, "{\"fullName\":\"Ada\"}")).isEqualTo(Json.parse("{\"firstName\":\"Ada\"}"));
        assertThat(up(SPLIT_NAME, "{\"port\":1}")).isEqualTo(Json.parse("{\"port\":1}"));

        assertThat(down(SPLIT_NAME, "{\"firstName\":\"Ada\",\"lastName\":\"Lovelace\"}"))
                .isEqualTo(Json.parse("{\"fullName\":\"Ada Lovelace\"}"));
        assertThat(down(SPLIT_NAME, "{\"lastName\":\"Lovelace\"}")).isEqualTo(Json.object());
    }

    @Test
    void oldClientsWriteThroughASplitField() {
        String stored = "{\"firstName\":\"Ada\",\"lastName\":\"Byron\",\"port\":1}";

        assertThat(write(SPLIT_NAME, stored, "{\"fullName\":\"Ada Lovelace\"}").document())
                .isEqualTo(Json.parse("{\"firstName\":\"Ada\",\"lastName\":\"Lovelace\",\"port\":1}"));
        assertThat(write(SPLIT_NAME, stored, "{\"fullName\":null}").document())
                .isEqualTo(Json.parse("{\"port\":1}"));
        assertThat(write(SPLIT_NAME, stored, "{\"fullName\":\"Ada Byron\"}").noOp()).isTrue();
    }

    @Test
    void valuesTheStepsCannotConvertAreRefusedInsteadOfDropped() {
        assertRefused("fullName", SPLIT_NAME, "{\"firstName\":\"Ada\"}", "{\"fullName\":\" \"}");
        // ohne bisherigen Wert entsteht kein einziger Diff; auch das darf nicht als „nichts geändert“ durchgehen
        assertRefused("fullName", SPLIT_NAME, "{\"port\":1}", "{\"fullName\":\" \"}");
        assertRefused("timeoutS", MILLISECONDS, "{}", "{\"timeoutS\":2000000000}");
    }

    @Test
    void changesAFieldsTypeInBothDirections() {
        assertThat(up(PORT_AS_TEXT, "{\"port\":80}")).isEqualTo(Json.parse("{\"port\":\"80\"}"));
        assertThat(down(PORT_AS_TEXT, "{\"port\":\"80\"}")).isEqualTo(Json.parse("{\"port\":80}"));
        // als Zahl nicht darstellbar: v1 sieht den Wert nicht, überschreibt ihn aber auch nicht
        assertThat(down(PORT_AS_TEXT, "{\"port\":\"http\"}")).isEqualTo(Json.object());
        assertThat(write(PORT_AS_TEXT, "{\"port\":\"http\"}", "{\"timeoutS\":1}").document())
                .isEqualTo(Json.parse("{\"port\":\"http\",\"timeoutS\":1}"));
        assertRefused("port", PORT_AS_TEXT, "{\"port\":\"http\"}", "{\"port\":80}");
    }

    @Test
    void scalesNumbersAndRoundsOnlyForReading() {
        assertThat(up(MILLISECONDS, "{\"timeoutS\":3}")).isEqualTo(Json.parse("{\"timeoutMs\":3000}"));
        assertThat(down(MILLISECONDS, "{\"timeoutMs\":1500}")).isEqualTo(Json.parse("{\"timeoutS\":2}"));

        assertThat(write(MILLISECONDS, "{\"timeoutMs\":1500}", "{\"timeoutS\":2,\"port\":1}").document())
                .isEqualTo(Json.parse("{\"timeoutMs\":1500,\"port\":1}"));
        assertThat(write(MILLISECONDS, "{\"timeoutMs\":3000}", "{\"timeoutS\":4}").document())
                .isEqualTo(Json.parse("{\"timeoutMs\":4000}"));
    }

    @Test
    void canChangeTheUnitOfAFieldThatKeepsItsName() {
        String sameName = """
                {"version":2,"fields":[{"name":"timeoutS","down":"map"}],
                 "migration":{"up":[{"scale":"timeoutS","to":"timeoutS","divisor":60}],
                              "down":[{"scale":"timeoutS","to":"timeoutS","factor":60}]}}""";

        assertThat(up(sameName, "{\"timeoutS\":120}")).isEqualTo(Json.parse("{\"timeoutS\":2}"));
        assertThat(write(sameName, "{\"timeoutS\":2}", "{\"timeoutS\":180}").document())
                .isEqualTo(Json.parse("{\"timeoutS\":3}"));
        assertRefused("timeoutS", sameName, "{\"timeoutS\":2}", "{\"timeoutS\":90}");
    }

    @Test
    void allStepsReadTheOriginalDocument() {
        String swap = """
                {"version":2,"fields":[{"name":"port","down":"map"},{"name":"timeoutS","down":"map"}],
                 "migration":{"up":[{"set":"port","template":"{timeoutS}"},{"set":"timeoutS","template":"{port}"}],
                              "down":[{"set":"port","template":"{timeoutS}"},{"set":"timeoutS","template":"{port}"}]}}""";

        assertThat(up(swap, "{\"port\":1,\"timeoutS\":2}")).isEqualTo(Json.parse("{\"port\":2,\"timeoutS\":1}"));
        assertThat(down(swap, "{\"port\":2,\"timeoutS\":1}")).isEqualTo(Json.parse("{\"port\":1,\"timeoutS\":2}"));
    }

    @Test
    void worksTogetherWithDerivedMigrations() {
        String mixed = """
                {"version":2,"major":true,"removes":["tags"],
                 "fields":[
                   {"name":"profile","type":{"enum":["PERF","SAFE"]},"replaces":["mode"],"down":"map",
                    "enumDownMapping":{"PERF":"fast","SAFE":"safe"}},
                   {"name":"title","type":"string","derived":"Port {port}"},
                   {"name":"port","type":"string","down":"map"}],
                 "migration":{"up":[{"set":"port","template":"{port}"}],"down":[{"set":"port","template":"{port}"}]}}""";

        assertThat(up(mixed, "{\"port\":80,\"mode\":\"fast\",\"tags\":[\"a\"]}"))
                .isEqualTo(Json.parse("{\"port\":\"80\",\"profile\":\"PERF\",\"title\":\"Port 80\"}"));
        assertThat(down(mixed, "{\"port\":\"80\",\"profile\":\"PERF\",\"title\":\"x\"}"))
                .isEqualTo(Json.parse("{\"port\":80,\"mode\":\"fast\"}"));
    }

    @Test
    void formatErrorsAreReported() {
        String port = "{\"name\":\"port\",\"type\":\"string\",\"down\":\"map\"}";
        String ok = "\"down\":[{\"set\":\"port\",\"template\":\"{port}\"}]";
        assertMigrationRejected("hoch", port, "\"hoch\":[]");
        assertMigrationRejected("up[0]", port, "\"up\":[{\"setze\":\"port\"}]," + ok);
        assertMigrationRejected("vorlage", port, "\"up\":[{\"set\":\"port\",\"vorlage\":\"x\"}]," + ok);
        assertMigrationRejected("template", port, "\"up\":[{\"set\":\"port\"}]," + ok);
        assertMigrationRejected("template", port, "\"up\":[{\"set\":\"port\",\"template\":\"{port\"}]," + ok);
        assertMigrationRejected("pattern", port, "\"up\":[{\"split\":\"port\",\"pattern\":\"(?<port>\"}]," + ok);
        assertMigrationRejected("Gruppe", port, "\"up\":[{\"split\":\"port\",\"pattern\":\".*\"}]," + ok);
        assertMigrationRejected("factor", port, "\"up\":[{\"scale\":\"port\",\"to\":\"port\"}]," + ok);
        assertMigrationRejected("factor", port, "\"up\":[{\"scale\":\"port\",\"to\":\"port\",\"factor\":0}]," + ok);
        assertThatThrownBy(() -> registry("""
                {"version":1,"fields":[{"name":"port","type":"int"}],
                 "migration":{"up":[{"set":"port","template":"{port}"}]}}"""))
                .isInstanceOf(SchemaDefinitionException.class).hasMessageContaining("ersten Version");
    }

    @Test
    void stepsMustMatchTheFields() {
        String port = "{\"name\":\"port\",\"type\":\"string\",\"down\":\"map\"}";
        String up = "\"up\":[{\"set\":\"port\",\"template\":\"{port}\"}]";
        String down = "\"down\":[{\"set\":\"port\",\"template\":\"{port}\"}]";

        assertMigrationRejected("migration.down", port, up);
        assertMigrationRejected("migration.up", port, down);
        assertMigrationRejected("gibtsnicht", port, "\"up\":[{\"set\":\"port\",\"template\":\"{gibtsnicht}\"}]," + down);
        assertMigrationRejected("gibtsnicht", port,
                "\"up\":[{\"set\":\"port\",\"template\":\"{port}\"},{\"set\":\"gibtsnicht\",\"template\":\"{port}\"}]," + down);
        assertMigrationRejected("mehrfach", port,
                "\"up\":[{\"set\":\"port\",\"template\":\"{port}\"},{\"set\":\"port\",\"template\":\"{mode}\"}]," + down);
        assertMigrationRejected("einfacher Wert", port, "\"up\":[{\"set\":\"port\",\"template\":\"{tags}\"}]," + down);
        assertMigrationRejected("int", port, "\"up\":[{\"scale\":\"port\",\"to\":\"port\",\"factor\":2}]," + down);
        assertMigrationRejected("map oder lossy", port.replace("map", "drop"), up + "," + down);
        assertMigrationRejected("enumDownMapping",
                "{\"name\":\"mode\",\"type\":{\"enum\":[\"fast\",\"safe\",\"eco\"]},\"down\":\"map\",\"enumDownMapping\":{\"eco\":\"safe\"}}",
                "\"up\":[{\"set\":\"mode\",\"template\":\"{mode}\"}],\"down\":[{\"set\":\"mode\",\"template\":\"{mode}\"}]");
        assertMigrationRejected("derived",
                "{\"name\":\"t\",\"type\":\"string\",\"derived\":\"{port}\"}",
                "\"up\":[{\"set\":\"t\",\"template\":\"{port}\"}]");
    }

    @Test
    void lossMustBeDeclared() {
        assertRejected("lossy", MILLISECONDS.replace("\"down\":\"lossy\"", "\"down\":\"map\""));
        assertRejected("Major", PORT_AS_TEXT.replace("\"down\":\"map\"}]", "\"down\":\"lossy\"}]"));
    }

    @Test
    void severalFieldsReplacingOneNeedSteps() {
        assertRejected("fullName", SPLIT_NAME.substring(0, SPLIT_NAME.indexOf("\"migration\"")).stripTrailing()
                .replaceAll(",$", "}"));
    }

    @Property(tries = 300)
    void unchangedWritesStayNoOps(@ForAll("documents") ObjectNode stored) {
        for (String v2 : List.of(SPLIT_NAME, PORT_AS_TEXT, MILLISECONDS)) {
            WritePipeline p = new WritePipeline(registry(V1, v2));
            ObjectNode doc = stored.deepCopy();
            doc.retain(p.registry().latest().fields().stream().map(f -> f.name()).toList());
            if (v2.equals(PORT_AS_TEXT) && doc.has("port")) {
                doc.put("port", doc.get("port").asText());
            }
            assertThat(p.write(doc, null, p.view(doc, 1), 1, REJECT).noOp()).isTrue();
        }
    }

    @Provide
    Arbitrary<ObjectNode> documents() {
        Arbitrary<String> text = Arbitraries.strings().withChars("ab 1").ofMaxLength(5).injectNull(0.2);
        Arbitrary<Integer> number = Arbitraries.integers().injectNull(0.2);
        return Combinators.combine(text, text, text, number, number, number).as((full, first, last, port, s, ms) -> {
            ObjectNode doc = Json.object();
            if (full != null) doc.put("fullName", full);
            if (first != null) doc.put("firstName", first);
            if (last != null) doc.put("lastName", last);
            if (port != null) doc.put("port", port);
            if (s != null) doc.put("timeoutS", s);
            if (ms != null) doc.put("timeoutMs", ms);
            return doc;
        });
    }
}

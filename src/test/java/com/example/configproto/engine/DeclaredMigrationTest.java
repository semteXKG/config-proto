package com.example.configproto.engine;

import static com.example.configproto.engine.FieldDeclaration.field;
import static com.example.configproto.engine.FieldType.INT;
import static com.example.configproto.engine.FieldType.STRING;
import static com.example.configproto.engine.FieldType.enumOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.configproto.engine.DownSpec.DownKind;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Migrationen, die die Engine allein aus den Deklarationen ableitet (ohne eigenen Code). */
class DeclaredMigrationTest {

    private static final FieldDeclaration NAME = field("name", STRING).required().build();

    private static SchemaRegistry registry(List<FieldDeclaration> v1, List<FieldDeclaration> v2,
                                           Migration... migrations) {
        return new SchemaRegistry(
                List.of(new SchemaVersion(1, true, v1), new SchemaVersion(2, true, v2)), List.of(migrations));
    }

    private static void assertUp(SchemaRegistry r, String v1, String v2) {
        assertThat((JsonNode) r.toLatest(Json.parse(v1), 1)).isEqualTo(Json.parse(v2));
    }

    private static void assertDown(SchemaRegistry r, String v2, String v1) {
        assertThat((JsonNode) r.toVersion(Json.parse(v2), 1)).isEqualTo(Json.parse(v1));
    }

    @Test
    void dropRemovesTheFieldOnDownAndDoesNotMaterializeItOnUp() {
        SchemaRegistry r = registry(List.of(NAME),
                List.of(NAME, field("retries", INT).since(2).defaultStatic(3).build()));

        assertDown(r, "{\"name\":\"x\",\"retries\":7}", "{\"name\":\"x\"}");
        assertUp(r, "{\"name\":\"x\"}", "{\"name\":\"x\"}");
    }

    @Test
    void replacingAFieldOfTheSameTypeIsARename() {
        SchemaRegistry r = registry(List.of(NAME, field("zone", STRING).build()),
                List.of(NAME, field("region", STRING).since(2).replaces("zone")
                        .down(DownKind.MAP, "umbenannt").build()));

        assertUp(r, "{\"name\":\"x\",\"zone\":\"eu\"}", "{\"name\":\"x\",\"region\":\"eu\"}");
        assertDown(r, "{\"name\":\"x\",\"region\":\"eu\"}", "{\"name\":\"x\",\"zone\":\"eu\"}");
        assertUp(r, "{\"name\":\"x\"}", "{\"name\":\"x\"}");
        assertThat(r.roundTripStableFields(1)).containsExactlyInAnyOrder("name", "region");
    }

    @Test
    void replacingAnEnumMapsValuesInBothDirections() {
        SchemaRegistry r = registry(List.of(NAME, field("mode", enumOf("fast", "safe")).build()),
                List.of(NAME, field("profile", enumOf("PERF", "SAFE")).since(2).replaces("mode")
                        .down(DownKind.MAP, "profile → mode")
                        .enumDownMapping(Map.of("PERF", "fast", "SAFE", "safe")).build()));

        assertUp(r, "{\"name\":\"x\",\"mode\":\"fast\"}", "{\"name\":\"x\",\"profile\":\"PERF\"}");
        assertDown(r, "{\"name\":\"x\",\"profile\":\"SAFE\"}", "{\"name\":\"x\",\"mode\":\"safe\"}");
        assertThat(r.roundTripStableFields(1)).containsExactlyInAnyOrder("name", "profile");
    }

    @Test
    void ambiguousEnumMappingUsesTheExplicitUpMapping() {
        SchemaRegistry r = registry(List.of(NAME, field("mode", enumOf("fast", "safe")).build()),
                List.of(NAME, field("profile", enumOf("PERF", "TURBO", "SAFE")).since(2).replaces("mode")
                        .down(DownKind.MAP, "profile → mode")
                        .enumDownMapping(Map.of("PERF", "fast", "TURBO", "fast", "SAFE", "safe"))
                        .enumUpMapping(Map.of("fast", "PERF")).build()));

        assertUp(r, "{\"name\":\"x\",\"mode\":\"fast\"}", "{\"name\":\"x\",\"profile\":\"PERF\"}");
        assertUp(r, "{\"name\":\"x\",\"mode\":\"safe\"}", "{\"name\":\"x\",\"profile\":\"SAFE\"}");
        assertDown(r, "{\"name\":\"x\",\"profile\":\"TURBO\"}", "{\"name\":\"x\",\"mode\":\"fast\"}");
        // TURBO → fast → PERF: nicht umkehrbar, also nicht round-trip-stabil
        assertThat(r.roundTripStableFields(1)).containsExactly("name");
    }

    @Test
    void extendedEnumFallsBackOnDownAndSurvivesUnrelatedWrites() {
        SchemaRegistry r = registry(List.of(NAME, field("mode", enumOf("a", "b")).build()),
                List.of(NAME, field("mode", enumOf("a", "b", "c"))
                        .down(DownKind.MAP, "c → b").enumDownMapping(Map.of("c", "b")).build()));
        JsonNode stored = Json.parse("{\"name\":\"x\",\"mode\":\"c\"}");

        assertDown(r, "{\"name\":\"x\",\"mode\":\"c\"}", "{\"name\":\"x\",\"mode\":\"b\"}");
        assertDown(r, "{\"name\":\"x\",\"mode\":\"a\"}", "{\"name\":\"x\",\"mode\":\"a\"}");
        assertUp(r, "{\"name\":\"x\",\"mode\":\"b\"}", "{\"name\":\"x\",\"mode\":\"b\"}");
        assertThat(r.roundTripStableFields(1)).containsExactly("name");

        WriteResult written = new WritePipeline(r).write(stored, null,
                Json.parse("{\"name\":\"neu\",\"mode\":\"b\"}"), 1, ConflictPolicy.REJECT);
        assertThat((JsonNode) written.document()).isEqualTo(Json.parse("{\"name\":\"neu\",\"mode\":\"c\"}"));
    }

    @Test
    void ownMigrationOnlyCoversWhatTheDeclarationsCannotExpress() {
        FieldDeclaration first = field("first", STRING).build();
        FieldDeclaration last = field("last", STRING).build();
        FieldDeclaration zone = field("zone", STRING).build();
        FieldDeclaration full = field("full", STRING).since(2).replaces("first", "last")
                .down(DownKind.LOSSY, "am ersten Leerzeichen trennen").build();
        FieldDeclaration region = field("region", STRING).since(2).replaces("zone")
                .down(DownKind.MAP, "umbenannt").build();
        Migration onlyFull = Migration.of(1, doc -> {
            var d = doc.deepCopy();
            d.put("full", d.remove("first").asText() + " " + d.remove("last").asText());
            return d;
        }, doc -> {
            var d = doc.deepCopy();
            String[] parts = d.remove("full").asText().split(" ", 2);
            return d.put("first", parts[0]).put("last", parts[1]);
        });
        SchemaRegistry r = registry(List.of(first, last, zone), List.of(full, region), onlyFull);

        assertUp(r, "{\"first\":\"A\",\"last\":\"B\",\"zone\":\"eu\"}", "{\"full\":\"A B\",\"region\":\"eu\"}");
        assertDown(r, "{\"full\":\"A B\",\"region\":\"eu\"}", "{\"first\":\"A\",\"last\":\"B\",\"zone\":\"eu\"}");
    }

    @Test
    void ownMigrationThatLeavesUndeclaredFieldsBehindFailsLoudly() {
        FieldDeclaration full = field("full", STRING).since(2).replaces("first", "last")
                .down(DownKind.LOSSY, "…").build();
        SchemaRegistry r = registry(
                List.of(field("first", STRING).build(), field("last", STRING).build()), List.of(full),
                Migration.of(1, d -> d.deepCopy(), d -> d.deepCopy()));

        assertThatThrownBy(() -> r.toLatest(Json.parse("{\"first\":\"A\"}"), 1))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("first");
        assertThatThrownBy(() -> r.toVersion(Json.parse("{\"full\":\"A B\"}"), 1))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("full");
    }
}

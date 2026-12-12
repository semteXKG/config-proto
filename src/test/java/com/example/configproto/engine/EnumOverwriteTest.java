package com.example.configproto.engine;

import static com.example.configproto.engine.ConflictPolicy.REJECT;
import static com.example.configproto.engine.FieldDeclaration.field;
import static com.example.configproto.engine.FieldType.STRING;
import static com.example.configproto.engine.FieldType.enumOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.configproto.engine.DownSpec.DownKind;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Alte Clients und Enum-Werte, die sie nicht kennen: v2 ergänzt {@code mode} um {@code c}, v1 sieht dafür
 * {@code b}. Ob ein v1-Client {@code c} durch einen anderen Wert ersetzen darf, steht in der Deklaration.
 */
class EnumOverwriteTest {

    private static final FieldDeclaration NAME = field("name", STRING).required().build();
    private static final JsonNode STORED = Json.parse("{\"name\":\"x\",\"mode\":\"c\"}");

    private static FieldDeclaration.Builder extendedMode() {
        return field("mode", enumOf("a", "b", "c")).down(DownKind.MAP, "c → b").enumDownMapping(Map.of("c", "b"));
    }

    private static WritePipeline pipeline(FieldDeclaration... v2AndLaterMode) {
        List<SchemaVersion> versions = new java.util.ArrayList<>();
        versions.add(new SchemaVersion(1, true, List.of(NAME, field("mode", enumOf("a", "b")).build())));
        for (FieldDeclaration mode : v2AndLaterMode) {
            versions.add(new SchemaVersion(versions.size() + 1, true, List.of(NAME, mode)));
        }
        return new WritePipeline(new SchemaRegistry(versions, List.of()));
    }

    private static JsonNode writeV1(WritePipeline p, JsonNode stored, String body) {
        return p.write(stored, null, Json.parse(body), 1, REJECT).document();
    }

    private static void assertProtected(WritePipeline p, String body) {
        assertThatThrownBy(() -> writeV1(p, STORED, body))
                .isInstanceOfSatisfying(UnprocessableException.class, e -> {
                    assertThat(e.kind()).isEqualTo(UnprocessableException.Kind.FIDELITY);
                    assertThat(e.violations()).singleElement().satisfies(v -> {
                        assertThat(v.path()).isEqualTo("mode");
                        assertThat(v.message()).contains("\"c\"").contains("enumOverwritableFromOlder");
                    });
                });
    }

    @Test
    void oldClientMayReplaceAnUnknownValueByDefault() {
        WritePipeline p = pipeline(extendedMode().build());

        assertThat(writeV1(p, STORED, "{\"name\":\"x\",\"mode\":\"a\"}"))
                .isEqualTo(Json.parse("{\"name\":\"x\",\"mode\":\"a\"}"));
        assertThat(writeV1(p, STORED, "{\"name\":\"x\",\"mode\":null}")).isEqualTo(Json.parse("{\"name\":\"x\"}"));
    }

    @Test
    void sendingBackTheFallbackValueNeverOverwrites() {
        WritePipeline p = pipeline(extendedMode().build());

        assertThat(writeV1(p, STORED, "{\"name\":\"neu\",\"mode\":\"b\"}"))
                .isEqualTo(Json.parse("{\"name\":\"neu\",\"mode\":\"c\"}"));
    }

    @Test
    void schemaCanForbidReplacingUnknownValues() {
        WritePipeline p = pipeline(extendedMode().enumOverwritableFromOlder(false).build());

        assertProtected(p, "{\"name\":\"x\",\"mode\":\"a\"}");
        assertProtected(p, "{\"name\":\"x\",\"mode\":null}");
        // Andere Felder und Werte, die der alte Client kennt, bleiben änderbar.
        assertThat(writeV1(p, STORED, "{\"name\":\"neu\",\"mode\":\"b\"}").get("mode").asText()).isEqualTo("c");
        assertThat(writeV1(p, Json.parse("{\"name\":\"x\",\"mode\":\"a\"}"), "{\"name\":\"x\",\"mode\":\"b\"}")
                .get("mode").asText()).isEqualTo("b");
        // Neue Clients betrifft der Schutz nicht.
        assertThat(p.write(STORED, null, Json.parse("{\"name\":\"x\",\"mode\":\"a\"}"), 2, REJECT)
                .document().get("mode").asText()).isEqualTo("a");
    }

    @Test
    void theNewestDeclarationDecidesAcrossSeveralVersions() {
        FieldDeclaration v2 = extendedMode().build();
        FieldDeclaration.Builder v3 = field("profile", enumOf("A", "B", "C")).since(3).replaces("mode")
                .down(DownKind.MAP, "profile → mode").enumDownMapping(Map.of("A", "a", "B", "b", "C", "c"));
        JsonNode stored = Json.parse("{\"name\":\"x\",\"profile\":\"C\"}");
        String body = "{\"name\":\"x\",\"mode\":\"a\"}";

        assertThat(writeV1(pipeline(v2, v3.build()), stored, body).get("profile").asText()).isEqualTo("A");
        assertThatThrownBy(() -> writeV1(pipeline(v2, v3.enumOverwritableFromOlder(false).build()), stored, body))
                .isInstanceOf(UnprocessableException.class);
    }

    @Test
    void concurrentChangeIsStillAConflict() {
        WritePipeline p = pipeline(extendedMode().build());
        JsonNode revision = Json.parse("{\"name\":\"x\",\"mode\":\"b\"}");

        assertThatThrownBy(() -> p.write(STORED, revision, Json.parse("{\"name\":\"x\",\"mode\":\"a\"}"), 1, REJECT))
                .isInstanceOf(ConflictException.class);
    }

    @Test
    void forbiddingMakesNoSenseForOtherTypes() {
        assertThatThrownBy(() -> new SchemaRegistry(List.of(new SchemaVersion(1, true,
                List.of(field("name", STRING).enumOverwritableFromOlder(false).build()))), List.of()))
                .isInstanceOfSatisfying(SchemaDefinitionException.class,
                        e -> assertThat(e.errors()).singleElement().asString().contains("enumOverwritableFromOlder"));
    }
}

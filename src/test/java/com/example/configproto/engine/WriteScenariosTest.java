package com.example.configproto.engine;

import static com.example.configproto.engine.ConflictPolicy.CLIENT_WINS;
import static com.example.configproto.engine.ConflictPolicy.REJECT;
import static com.example.configproto.engine.ConflictPolicy.STORED_WINS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.configproto.Fixtures;
import com.example.configproto.schema.example.ExampleSchema;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** Die Pflicht-Testszenarien 1–10 aus SPEC.md auf Engine-Ebene (ohne Spring). */
class WriteScenariosTest {

    private final SchemaRegistry registry = ExampleSchema.registry();
    private final WritePipeline pipeline = new WritePipeline(registry);
    private final ObjectNode stored = Fixtures.stored();

    private ObjectNode downTo(JsonNode doc, int k) {
        return registry.toVersion(doc, k);
    }

    private static List<String> opSummary(WriteResult r) {
        return r.delta().stream().map(op -> op.kind() + " " + op.path()).toList();
    }

    @Test
    @DisplayName("1: v1 ändert port auf 9090 → url folgt, timeoutMs und labels bleiben")
    void scenario01_v1ChangesPort() {
        ObjectNode w = downTo(stored, 1);
        w.put("port", 9090);

        WriteResult r = pipeline.write(stored, null, w, 1, REJECT);

        assertThat(r.noOp()).isFalse();
        assertThat(opSummary(r)).containsExactly("SET url");
        JsonNode d = r.document();
        assertThat(d.get("url").asText()).isEqualTo("http://10.0.4.12:9090");
        assertThat(d.get("timeoutMs").asInt()).isEqualTo(30000);
        assertThat(d.get("labels")).isEqualTo(stored.get("labels"));
        assertThat(d.get("profile").asText()).isEqualTo("PERF");
        assertThat(d.get("name").asText()).isEqualTo("Sensor Halle 3");
    }

    @Test
    @DisplayName("2: v1 schickt down(stored,1) unverändert → No-op")
    void scenario02_unchangedWriteIsNoOp() {
        WriteResult r = pipeline.write(stored, null, downTo(stored, 1), 1, REJECT);

        assertThat(r.noOp()).isTrue();
        assertThat(r.delta()).isEmpty();
        assertThat(r.document()).isEqualTo(stored);
    }

    @Test
    @DisplayName("3: v1 setzt mode auf safe → profile SAFE")
    void scenario03_modeMapsToProfile() {
        ObjectNode w = downTo(stored, 1);
        w.put("mode", "safe");

        WriteResult r = pipeline.write(stored, null, w, 1, REJECT);

        assertThat(opSummary(r)).containsExactly("SET profile");
        assertThat(r.document().get("profile").asText()).isEqualTo("SAFE");
        assertThat(r.document().get("url").asText()).isEqualTo("http://10.0.4.12:8080");
    }

    @Test
    @DisplayName("4: v2 ändert timeoutMs, löscht l1, ändert l2.value, fügt l3 hinzu → genau 4 Ops")
    void scenario04_v2LabelEdits() {
        ObjectNode w = downTo(stored, 2);
        w.put("timeoutMs", 10000);
        ArrayNode labels = w.putArray("labels");
        labels.addObject().put("id", "l2").put("key", "owner").put("value", "platform");
        labels.addObject().put("id", "l3").put("key", "team").put("value", "sensors");

        WriteResult r = pipeline.write(stored, null, w, 2, REJECT);

        assertThat(opSummary(r)).containsExactlyInAnyOrder(
                "SET timeoutMs", "DEL labels[id=l1]", "SET labels[id=l2].value", "SET labels[id=l3]");
        JsonNode d = r.document();
        assertThat(d.get("timeoutMs").asInt()).isEqualTo(10000);
        assertThat(d.get("labels")).isEqualTo(Json.parse("""
                [{"id":"l2","key":"owner","value":"platform"},{"id":"l3","key":"team","value":"sensors"}]"""));
        assertThat(d.get("url").asText()).isEqualTo("http://10.0.4.12:8080");
    }

    @Nested
    @DisplayName("5: paralleler Write mit If-Match auf alte Revision")
    class Scenario05 {
        private final ObjectNode rev1 = stored;
        private final ObjectNode current = stored.deepCopy().put("url", "http://10.0.4.99:8080");

        private ObjectNode v1ChangesPort() {
            ObjectNode w = downTo(rev1, 1);
            w.put("port", 9090);
            return w;
        }

        @Test
        @DisplayName("url-Host inzwischen geändert, v1 ändert Port → 409 auf url")
        void conflictOnUrl() {
            assertThatThrownBy(() -> pipeline.write(current, rev1, v1ChangesPort(), 1, REJECT))
                    .isInstanceOfSatisfying(ConflictException.class, e -> assertThat(e.conflicts())
                            .singleElement()
                            .satisfies(c -> {
                                assertThat(c.path().toString()).isEqualTo("url");
                                assertThat(c.from().asText()).isEqualTo("http://10.0.4.12:8080");
                                assertThat(c.to().asText()).isEqualTo("http://10.0.4.12:9090");
                                assertThat(c.stored().asText()).isEqualTo("http://10.0.4.99:8080");
                            }));
        }

        @Test
        @DisplayName("STORED_WINS: Client-Änderung wird verworfen und gemeldet")
        void storedWins() {
            WriteResult r = pipeline.write(current, rev1, v1ChangesPort(), 1, STORED_WINS);

            assertThat(r.noOp()).isTrue();
            assertThat(r.document()).isEqualTo(current);
            assertThat(r.resolvedConflicts()).extracting(c -> c.path().toString()).containsExactly("url");
        }

        @Test
        @DisplayName("CLIENT_WINS: Client-Wert überschreibt")
        void clientWins() {
            WriteResult r = pipeline.write(current, rev1, v1ChangesPort(), 1, CLIENT_WINS);

            assertThat(r.document().get("url").asText()).isEqualTo("http://10.0.4.12:9090");
            assertThat(r.resolvedConflicts()).hasSize(1);
        }

        @Test
        @DisplayName("parallele Änderung an einem anderen Feld ist kein Konflikt")
        void unrelatedConcurrentChangeMerges() {
            ObjectNode other = stored.deepCopy().put("timeoutMs", 1000);

            WriteResult r = pipeline.write(other, rev1, v1ChangesPort(), 1, REJECT);

            assertThat(r.document().get("url").asText()).isEqualTo("http://10.0.4.12:9090");
            assertThat(r.document().get("timeoutMs").asInt()).isEqualTo(1000);
        }

        @Test
        @DisplayName("gleiche Änderung parallel schon gespeichert → idempotent, kein Konflikt")
        void sameChangeIsIdempotent() {
            ObjectNode already = stored.deepCopy().put("url", "http://10.0.4.12:9090");

            WriteResult r = pipeline.write(already, rev1, v1ChangesPort(), 1, REJECT);

            assertThat(r.noOp()).isTrue();
        }
    }

    @Test
    @DisplayName("6: naiver Replace würde timeoutMs/labels verlieren (Gegenprobe)")
    void scenario06_naiveReplaceLosesFields() {
        ObjectNode w = downTo(stored, 1);
        w.put("port", 9090);

        ObjectNode naive = registry.toLatest(w, 1);
        assertThat(naive.has("timeoutMs")).isFalse();
        assertThat(naive.has("labels")).isFalse();

        JsonNode viaDiff = pipeline.write(stored, null, w, 1, REJECT).document();
        assertThat(viaDiff.get("timeoutMs").asInt()).isEqualTo(30000);
        assertThat(viaDiff.get("labels")).hasSize(2);
    }

    @Nested
    @DisplayName("7: gespeicherte url mit https und Pfad")
    class Scenario07 {
        private final ObjectNode withPath = stored.deepCopy().put("url", "https://10.0.4.12:8443/api");

        @Test
        @DisplayName("v1 ändert Port → 422 aus dem Fidelity-Check")
        void portChangeWouldLosePath() {
            ObjectNode w = downTo(withPath, 1);
            assertThat(w.get("port").asInt()).isEqualTo(8443);
            w.put("port", 9090);

            assertThatThrownBy(() -> pipeline.write(withPath, null, w, 1, REJECT))
                    .isInstanceOfSatisfying(UnprocessableException.class, e -> {
                        assertThat(e.kind()).isEqualTo(UnprocessableException.Kind.FIDELITY);
                        assertThat(e.violations()).extracting(Violation::path).containsExactly("port");
                        assertThat(e.violations().get(0).message()).contains("nicht darstellbar");
                    });
        }

        @Test
        @DisplayName("Änderungen an anderen Feldern bleiben möglich, url bleibt unangetastet")
        void otherChangesStillWork() {
            ObjectNode w = downTo(withPath, 1);
            w.put("name", "Sensor Halle 4");

            WriteResult r = pipeline.write(withPath, null, w, 1, REJECT);

            assertThat(r.document().get("url").asText()).isEqualTo("https://10.0.4.12:8443/api");
            assertThat(r.document().get("name").asText()).isEqualTo("Sensor Halle 4");
        }
    }

    @Nested
    @DisplayName("8: Weglassen ist kein Löschen")
    class Scenario08 {

        @Test
        @DisplayName("v1-Client lässt host und mode weg (omitempty) → nichts wird gelöscht")
        void v1OmitsOptionalFields() {
            ObjectNode w = Json.object().put("name", "Sensor Halle 3").put("port", 9090);

            WriteResult r = pipeline.write(stored, null, w, 1, REJECT);

            assertThat(opSummary(r)).containsExactly("SET url");
            JsonNode d = r.document();
            assertThat(d.get("url").asText()).isEqualTo("http://10.0.4.12:9090");
            assertThat(d.get("profile").asText()).isEqualTo("PERF");
            assertThat(d.get("timeoutMs").asInt()).isEqualTo(30000);
            assertThat(d.get("labels")).hasSize(2);
        }

        @Test
        @DisplayName("v2-Client lässt timeoutMs und labels weg → No-op")
        void v2OmitsDefaultedFields() {
            ObjectNode w = downTo(stored, 2);
            w.remove("timeoutMs");
            w.remove("labels");

            assertThat(pipeline.write(stored, null, w, 2, REJECT).noOp()).isTrue();
        }

        @Test
        @DisplayName("explizites null auf optionalem Feld löscht (timeoutMs fällt auf Default zurück)")
        void explicitNullDeletes() {
            ObjectNode w = downTo(stored, 2);
            w.putNull("timeoutMs");

            WriteResult r = pipeline.write(stored, null, w, 2, REJECT);

            assertThat(pipeline.view(r.document(), 2).get("timeoutMs").asInt()).isEqualTo(5000);
        }

        @Test
        @DisplayName("explizites null auf Pflichtfeld → 422")
        void explicitNullOnRequiredIsRejected() {
            ObjectNode w = downTo(stored, 1);
            w.putNull("name");

            assertThatThrownBy(() -> pipeline.write(stored, null, w, 1, REJECT))
                    .isInstanceOfSatisfying(UnprocessableException.class,
                            e -> assertThat(e.violations()).extracting(Violation::path).contains("name"));
        }

        @Test
        @DisplayName("host löschen würde port als Nachbarwert zerstören → 422")
        void deletingHostWouldLosePort() {
            ObjectNode w = downTo(stored, 1);
            w.putNull("host");

            assertThatThrownBy(() -> pipeline.write(stored, null, w, 1, REJECT))
                    .isInstanceOfSatisfying(UnprocessableException.class, e -> {
                        assertThat(e.kind()).isEqualTo(UnprocessableException.Kind.FIDELITY);
                        assertThat(e.violations()).extracting(Violation::path).contains("port");
                    });
        }
    }

    @Nested
    @DisplayName("9: Create über v1")
    class Scenario09 {

        @Test
        @DisplayName("ergibt ein gültiges v3-Objekt mit abgeleiteten Werten und Defaults")
        void createViaV1() {
            JsonNode w = Json.parse("""
                    {"name":"Neu","host":"10.0.0.1","port":80,"mode":"safe"}""");

            WriteResult r = pipeline.write(null, null, w, 1, REJECT);

            JsonNode d = r.document();
            assertThat(d).isEqualTo(Json.parse("""
                    {"name":"Neu","url":"http://10.0.0.1:80","profile":"SAFE"}"""));
            assertThat(Validator.validate(d, registry.version(3).fields())).isEmpty();
            ObjectNode v3 = pipeline.view(d, 3);
            assertThat(v3.get("timeoutMs").asInt()).isEqualTo(5000);
            assertThat(v3.get("labels")).isEmpty();
        }

        @Test
        @DisplayName("ohne Pflichtfeld name → 422")
        void createWithoutNameIsRejected() {
            assertThatThrownBy(() -> pipeline.write(null, null, Json.parse("{\"host\":\"h\"}"), 1, REJECT))
                    .isInstanceOfSatisfying(UnprocessableException.class,
                            e -> assertThat(e.violations()).extracting(Violation::path).containsExactly("name"));
        }

        @Test
        @DisplayName("unbekanntes Feld der Client-Version → 422 statt stillem Verwerfen")
        void unknownFieldIsRejected() {
            JsonNode w = Json.parse("{\"name\":\"x\",\"timeoutMs\":1}");

            assertThatThrownBy(() -> pipeline.write(null, null, w, 1, REJECT))
                    .isInstanceOfSatisfying(UnprocessableException.class,
                            e -> assertThat(e.violations()).extracting(Violation::path).containsExactly("timeoutMs"));
        }
    }

    @Test
    @DisplayName("10: Write in Version mit Status READ_ONLY → 410 (VersionGoneException)")
    void scenario10_readOnlyVersionRejectsWrites() {
        VersionLifecycle lifecycle = new VersionLifecycle(registry,
                Map.of(1, new VersionPolicy(VersionStatus.READ_ONLY, null, null)));

        lifecycle.checkReadable(1);
        assertThatThrownBy(() -> lifecycle.checkWritable(1))
                .isInstanceOfSatisfying(VersionGoneException.class,
                        e -> assertThat(e.status()).isEqualTo(VersionStatus.READ_ONLY));
        lifecycle.checkWritable(2);
    }
}

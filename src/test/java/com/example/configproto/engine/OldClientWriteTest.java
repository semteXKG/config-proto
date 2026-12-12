package com.example.configproto.engine;

import static com.example.configproto.engine.ConflictPolicy.REJECT;
import static com.example.configproto.engine.FieldDeclaration.field;
import static com.example.configproto.engine.FieldType.INT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.configproto.Fixtures;
import com.example.configproto.engine.DownSpec.DownKind;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Randfälle beim Schreiben über alte Versionen: nichts geht still verloren, nichts wird grundlos blockiert. */
class OldClientWriteTest {

    private static final FieldDeclaration TIMEOUT = field("timeout", INT).defaultStatic(5).build();

    private static WriteResult v1Writes(FieldDeclaration v2Field, String stored, String written) {
        return new WritePipeline(new SchemaRegistry(
                List.of(new SchemaVersion(1, true, List.of(TIMEOUT)), new SchemaVersion(2, true, List.of(v2Field))),
                List.of())).write(Json.parse(stored), null, Json.parse(written), 1, REJECT);
    }

    @Test
    void aValueTheLatestVersionCannotHoldIsNotReportedAsNoOp() {
        // port ohne host ergibt keine url: der Diff in v3 ist leer, obwohl der Client etwas geändert hat
        WritePipeline pipeline = new WritePipeline(Fixtures.registry());

        assertThatThrownBy(() -> pipeline.write(Json.parse("{\"name\":\"x\"}"), null,
                Json.parse("{\"name\":\"x\",\"port\":80}"), 1, REJECT))
                .isInstanceOfSatisfying(UnprocessableException.class,
                        e -> assertThat(e.violations()).extracting(Violation::path).containsExactly("port"));
    }

    @Test
    void aChangedDefaultDoesNotBlockOldClients() {
        FieldDeclaration newDefault = field("timeout", INT).defaultStatic(9).build();

        assertThat((JsonNode) v1Writes(newDefault, "{}", "{\"timeout\":7}").document())
                .isEqualTo(Json.parse("{\"timeout\":7}"));
        assertThat(v1Writes(newDefault, "{}", "{\"timeout\":5}").noOp()).isTrue();
    }

    @Test
    void aRenameWithoutTheOldDefaultDoesNotBlockOldClients() {
        FieldDeclaration renamed = field("limit", INT).since(2).replaces("timeout").down(DownKind.MAP, "").build();

        assertThat((JsonNode) v1Writes(renamed, "{}", "{\"timeout\":7}").document())
                .isEqualTo(Json.parse("{\"limit\":7}"));
    }
}

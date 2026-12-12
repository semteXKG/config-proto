package com.example.configproto.engine;

import static com.example.configproto.engine.FieldDeclaration.field;
import static com.example.configproto.engine.FieldType.INT;
import static com.example.configproto.engine.FieldType.STRING;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.configproto.engine.DownSpec.DownKind;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Gespeicherte Dokumente beim Hinzufügen einer Version in die neue Version heben, ohne stillen Verlust. */
class SchemaUpgradeTest {

    private static final FieldDeclaration NAME = field("name", STRING).required().build();
    private static final FieldDeclaration HOST = field("host", STRING).build();
    private static final FieldDeclaration PORT = field("port", INT).build();
    private static final SchemaVersion V1 = new SchemaVersion(1, true, List.of(NAME, HOST, PORT));

    private final List<Violation> violations = new ArrayList<>();

    private JsonNode lift(String stored, FieldDeclaration... v2) {
        WritePipeline from = new WritePipeline(new SchemaRegistry(List.of(V1), List.of()));
        WritePipeline to = new WritePipeline(
                new SchemaRegistry(List.of(V1, new SchemaVersion(2, true, List.of(v2))), List.of()));
        return SchemaUpgrade.lift(from, to, Json.parse(stored), violations);
    }

    private static FieldDeclaration url() {
        return field("url", STRING).since(2).replaces("host", "port")
                .defaultDerived(Template.parse("http://{host}[:{port}]"))
                .down(DownKind.LOSSY, "", "http://(?<host>[^:]+)(?::(?<port>\\d+))?").build();
    }

    @Test
    void liftsTheDocumentIntoTheNewVersion() {
        assertThat(lift("{\"name\":\"x\",\"host\":\"h\",\"port\":80}", NAME, url()))
                .isEqualTo(Json.parse("{\"name\":\"x\",\"url\":\"http://h:80\"}"));
        assertThat(violations).isEmpty();
    }

    @Test
    void reportsValuesTheNewVersionCannotHold() {
        lift("{\"name\":\"x\",\"port\":80}", NAME, url());

        assertThat(violations).extracting(Violation::path).containsExactly("port");
    }

    @Test
    void explicitlyRemovedFieldsAreNotReported() {
        assertThat(lift("{\"name\":\"x\",\"port\":80}", NAME, HOST)).isEqualTo(Json.parse("{\"name\":\"x\"}"));
        assertThat(violations).isEmpty();
    }

    @Test
    void reportsMissingRequiredValues() {
        lift("{\"name\":\"x\"}", NAME, HOST, PORT,
                field("zone", STRING).since(2).required().creatableFromOlder(false).build());

        assertThat(violations).extracting(Violation::path).containsExactly("zone");
    }

    @Test
    void storesDefaultsThatAreDeclaredAsMaterialized() {
        assertThat(lift("{\"name\":\"x\"}", NAME, HOST, PORT,
                field("a", INT).since(2).required().defaultStatic(1).materializeDefault(true).build(),
                field("b", INT).since(2).required().defaultStatic(2).build()))
                .isEqualTo(Json.parse("{\"name\":\"x\",\"a\":1}"));
        assertThat(violations).isEmpty();
    }
}

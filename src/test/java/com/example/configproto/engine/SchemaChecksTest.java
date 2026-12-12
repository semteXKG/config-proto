package com.example.configproto.engine;

import static com.example.configproto.engine.FieldDeclaration.field;
import static com.example.configproto.engine.FieldType.INT;
import static com.example.configproto.engine.FieldType.STRING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.configproto.engine.DownSpec.DownKind;
import com.example.configproto.schema.example.ExampleSchema;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/** Prüfregeln, die die Registry beim Start durchsetzt. */
class SchemaChecksTest {

    private static final FieldDeclaration NAME = field("name", STRING).required().build();

    private static Migration identity(int from) {
        return Migration.of(from, d -> d.deepCopy(), d -> d.deepCopy());
    }

    private static SchemaRegistry twoVersions(boolean v2Major, FieldDeclaration... v2Fields) {
        List<FieldDeclaration> v2 = new java.util.ArrayList<>(List.of(NAME));
        v2.addAll(List.of(v2Fields));
        return new SchemaRegistry(
                List.of(new SchemaVersion(1, true, List.of(NAME)), new SchemaVersion(2, v2Major, v2)),
                List.of(identity(1)));
    }

    private static void assertStartFailure(Runnable build, String messagePart) {
        assertThatThrownBy(build::run)
                .isInstanceOfSatisfying(SchemaDefinitionException.class,
                        e -> assertThat(e.errors()).anySatisfy(err -> assertThat(err).contains(messagePart)));
    }

    @Test
    void exampleSchemaPassesAllChecks() {
        assertThatCode(ExampleSchema::registry).doesNotThrowAnyException();
    }

    @Test
    void requiredWithoutDefaultMustNotBeCreatableFromOlder() {
        assertStartFailure(() -> twoVersions(false, field("zone", STRING).since(2).required().build()),
                "creatableFromOlder");

        assertThatCode(() -> twoVersions(false,
                field("zone", STRING).since(2).required().creatableFromOlder(false).build()))
                .doesNotThrowAnyException();
        assertThatCode(() -> twoVersions(false,
                field("zone", STRING).since(2).required().defaultStatic("eu").build()))
                .doesNotThrowAnyException();
    }

    @Test
    void derivedFieldWhoseSourcesRemainMustDropOnDown() {
        FieldDeclaration first = field("first", STRING).build();
        FieldDeclaration display = field("display", STRING).since(2)
                .defaultDerived("{first}", "first")
                .down(DownKind.MAP, "display → first")
                .build();

        assertStartFailure(() -> new SchemaRegistry(
                        List.of(new SchemaVersion(1, true, List.of(NAME, first)),
                                new SchemaVersion(2, false, List.of(NAME, first, display))),
                        List.of(identity(1))),
                "down: drop");
    }

    @Test
    void lossyDownRequiresMajorVersion() {
        FieldDeclaration lossy = field("x", INT).since(2).down(DownKind.LOSSY, "verliert x").build();

        assertStartFailure(() -> twoVersions(false, lossy), "Major");
        assertThatCode(() -> twoVersions(true, lossy)).doesNotThrowAnyException();
    }

    @Test
    void enumExtensionNeedsDownMappingForEveryNewValue() {
        FieldDeclaration v1Mode = field("mode", FieldType.enumOf("a", "b")).build();
        FieldDeclaration v2Mode = field("mode", FieldType.enumOf("a", "b", "c")).build();
        FieldDeclaration v2ModeMapped = field("mode", FieldType.enumOf("a", "b", "c"))
                .down(DownKind.MAP, "c → b").enumDownMapping(Map.of("c", "b")).build();
        UnaryOperator<List<FieldDeclaration>> withName = l -> {
            var all = new java.util.ArrayList<>(List.of(NAME));
            all.addAll(l);
            return all;
        };

        assertStartFailure(() -> new SchemaRegistry(
                        List.of(new SchemaVersion(1, true, withName.apply(List.of(v1Mode))),
                                new SchemaVersion(2, false, withName.apply(List.of(v2Mode)))),
                        List.of(identity(1))),
                "'c'");
        assertThatCode(() -> new SchemaRegistry(
                List.of(new SchemaVersion(1, true, withName.apply(List.of(v1Mode))),
                        new SchemaVersion(2, false, withName.apply(List.of(v2ModeMapped)))),
                List.of(identity(1))))
                .doesNotThrowAnyException();
    }

    @Test
    void replacingEnumNeedsMappingForAllValues() {
        FieldDeclaration mode = field("mode", FieldType.enumOf("fast", "safe")).build();
        FieldDeclaration profile = field("profile", FieldType.enumOf("PERF", "SAFE", "ECO")).since(2)
                .replaces("mode").down(DownKind.MAP, "profile → mode")
                .enumDownMapping(Map.of("PERF", "fast", "SAFE", "safe"))
                .build();

        assertStartFailure(() -> new SchemaRegistry(
                        List.of(new SchemaVersion(1, true, List.of(NAME, mode)),
                                new SchemaVersion(2, false, List.of(NAME, profile))),
                        List.of(identity(1))),
                "'ECO'");
    }

    @Test
    void removingFieldWithoutReplacementRequiresMajor() {
        FieldDeclaration extra = field("extra", STRING).build();

        assertStartFailure(() -> new SchemaRegistry(
                        List.of(new SchemaVersion(1, true, List.of(NAME, extra)),
                                new SchemaVersion(2, false, List.of(NAME))),
                        List.of(identity(1))),
                "extra");
    }

    @Test
    void stepsCoveredByDeclarationsNeedNoMigration() {
        FieldDeclaration retries = field("retries", INT).since(2).defaultStatic(3).build();

        assertThatCode(() -> new SchemaRegistry(
                List.of(new SchemaVersion(1, true, List.of(NAME)),
                        new SchemaVersion(2, false, List.of(NAME, retries))),
                List.of()))
                .doesNotThrowAnyException();
    }

    @Test
    void fieldsThatNeedLogicRequireAMigration() {
        FieldDeclaration host = field("host", STRING).build();
        FieldDeclaration port = field("port", INT).build();
        FieldDeclaration url = field("url", STRING).since(2).replaces("host", "port")
                .defaultDerived("http://{host}:{port}", "host", "port")
                .down(DownKind.LOSSY, "parsen").build();
        FieldDeclaration display = field("display", STRING).since(2).defaultDerived("{host}", "host").build();
        FieldDeclaration portAsText = field("port", STRING).build();

        for (List<FieldDeclaration> v2 : List.of(
                List.of(NAME, url), List.of(NAME, host, port, display), List.of(NAME, host, portAsText))) {
            List<SchemaVersion> versions = List.of(
                    new SchemaVersion(1, true, List.of(NAME, host, port)), new SchemaVersion(2, true, v2));
            assertStartFailure(() -> new SchemaRegistry(versions, List.of()), "braucht eine eigene Migration");
            assertThatCode(() -> new SchemaRegistry(versions, List.of(identity(1)))).doesNotThrowAnyException();
        }
    }

    @Test
    void migrationForAStepThatDoesNotExistIsAStartError() {
        assertStartFailure(() -> new SchemaRegistry(
                List.of(new SchemaVersion(1, true, List.of(NAME))), List.of(identity(1))), "v1→v2");
    }

    @Test
    void ambiguousOrMissingEnumUpMappingIsAStartError() {
        FieldDeclaration mode = field("mode", FieldType.enumOf("fast", "safe")).build();
        FieldDeclaration.Builder profile = field("profile", FieldType.enumOf("PERF", "TURBO")).since(2)
                .replaces("mode").down(DownKind.MAP, "profile → mode")
                .enumDownMapping(Map.of("PERF", "fast", "TURBO", "fast"));
        java.util.function.Function<Map<String, String>, Runnable> build = up -> () -> new SchemaRegistry(
                List.of(new SchemaVersion(1, true, List.of(NAME, mode)),
                        new SchemaVersion(2, false, List.of(NAME, profile.enumUpMapping(up).build()))),
                List.of());

        // fast ist mehrdeutig, safe hat gar kein Ziel
        assertStartFailure(build.apply(Map.of()), "'fast'");
        assertStartFailure(build.apply(Map.of()), "'safe'");
        assertStartFailure(build.apply(Map.of("fast", "PERF", "safe", "GIBTSNICHT")), "'GIBTSNICHT'");
        assertThatCode(() -> build.apply(Map.of("fast", "PERF", "safe", "PERF")).run()).doesNotThrowAnyException();
    }

    @Test
    void enumUpMappingMustBeConsistentWithDownMapping() {
        FieldDeclaration mode = field("mode", FieldType.enumOf("fast", "safe")).build();
        FieldDeclaration crossed = field("profile", FieldType.enumOf("PERF", "SAFE")).since(2)
                .replaces("mode").down(DownKind.MAP, "profile → mode")
                .enumDownMapping(Map.of("PERF", "fast", "SAFE", "safe"))
                .enumUpMapping(Map.of("fast", "SAFE")).build();

        assertStartFailure(() -> new SchemaRegistry(
                List.of(new SchemaVersion(1, true, List.of(NAME, mode)),
                        new SchemaVersion(2, false, List.of(NAME, crossed))), List.of()), "'fast'");
    }
}

package com.example.configproto.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.configproto.schema.example.ExampleSchema;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Set;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

/** Property-Tests aus SPEC.md: Lens-Gesetz und No-op für unveränderte Writes. */
class RoundTripPropertiesTest {

    private static final SchemaRegistry REGISTRY = ExampleSchema.registry();
    private static final WritePipeline PIPELINE = new WritePipeline(REGISTRY);

    @Property(tries = 500)
    void upOfDownRestoresEveryFieldThatIsNeitherLossyNorHidden(
            @ForAll("latestDocuments") ObjectNode x, @ForAll("versions") int k) {
        ObjectNode roundTrip = REGISTRY.toLatest(REGISTRY.toVersion(x, k), k);

        Set<String> stable = REGISTRY.roundTripStableFields(k);
        for (String field : stable) {
            assertThat(Json.same(roundTrip.get(field), x.get(field)))
                    .as("Feld %s nach up(down(x, %d)): %s statt %s", field, k, roundTrip.get(field), x.get(field))
                    .isTrue();
        }
        if (k == REGISTRY.latestVersion()) {
            assertThat(roundTrip).isEqualTo(x);
        }
    }

    @Property(tries = 500)
    void writingDownOfStoredUnchangedIsAlwaysNoOp(
            @ForAll("latestDocuments") ObjectNode stored, @ForAll("versions") int k) {
        WriteResult raw = PIPELINE.write(stored, null, REGISTRY.toVersion(stored, k), k, ConflictPolicy.REJECT);
        assertThat(raw.noOp()).isTrue();

        WriteResult normalized = PIPELINE.write(stored, null, PIPELINE.view(stored, k), k, ConflictPolicy.REJECT);
        assertThat(normalized.noOp()).isTrue();
    }

    @Property(tries = 300)
    void migrationsArePureAndDoNotMutateTheirInput(
            @ForAll("latestDocuments") ObjectNode x, @ForAll("versions") int k) {
        ObjectNode before = x.deepCopy();

        ObjectNode first = REGISTRY.toVersion(x, k);
        ObjectNode second = REGISTRY.toVersion(x, k);
        ObjectNode firstCopy = first.deepCopy();
        REGISTRY.toLatest(first, k);

        assertThat(x).isEqualTo(before);
        assertThat(first).isEqualTo(second).isEqualTo(firstCopy);
    }

    @Example
    void stableFieldsMatchTheDeclarations() {
        assertThat(REGISTRY.roundTripStableFields(1)).containsExactlyInAnyOrder("name", "profile");
        assertThat(REGISTRY.roundTripStableFields(2))
                .containsExactlyInAnyOrder("name", "profile", "timeoutMs", "labels");
        assertThat(REGISTRY.roundTripStableFields(3))
                .containsExactlyInAnyOrder("name", "url", "profile", "timeoutMs", "labels");
    }

    @Provide
    Arbitrary<Integer> versions() {
        return Arbitraries.of(REGISTRY.versions().stream().map(SchemaVersion::number).toList());
    }

    private record Label(String id, String key, String value) {
    }

    @Provide
    Arbitrary<ObjectNode> latestDocuments() {
        Arbitrary<String> names = Arbitraries.strings().ofMinLength(1).ofMaxLength(20);
        Arbitrary<String> hosts = Arbitraries.strings().withCharRange('a', 'z').ofMinLength(1).ofMaxLength(10);
        Arbitrary<Integer> ports = Arbitraries.integers().between(1, 65535);
        Arbitrary<String> urls = Combinators.combine(
                        Arbitraries.of("http", "https"),
                        hosts,
                        ports.injectNull(0.3),
                        Arbitraries.of("", "", "/api", "/a/b?x=1"))
                .as((scheme, host, port, path) -> scheme + "://" + host + (port == null ? "" : ":" + port) + path);
        Arbitrary<String> profiles = Arbitraries.of("PERF", "SAFE");
        Arbitrary<Integer> timeouts = Arbitraries.integers().between(0, 600_000);
        Arbitrary<List<Label>> labels = Combinators.combine(
                        Arbitraries.strings().withCharRange('a', 'z').ofMinLength(1).ofMaxLength(4),
                        Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(8),
                        Arbitraries.strings().ofMaxLength(8).injectNull(0.3))
                .as(Label::new)
                .list().ofMaxSize(4).uniqueElements(Label::id);

        return Combinators.combine(
                        names,
                        urls.injectNull(0.2),
                        profiles.injectNull(0.2),
                        timeouts.injectNull(0.3),
                        labels.injectNull(0.3))
                .as((name, url, profile, timeout, labelList) -> {
                    ObjectNode doc = Json.object().put("name", name);
                    if (url != null) {
                        doc.put("url", url);
                    }
                    if (profile != null) {
                        doc.put("profile", profile);
                    }
                    if (timeout != null) {
                        doc.put("timeoutMs", timeout);
                    }
                    if (labelList != null) {
                        ArrayNode arr = doc.putArray("labels");
                        for (Label l : labelList) {
                            ObjectNode el = arr.addObject().put("id", l.id()).put("key", l.key());
                            if (l.value() != null) {
                                el.put("value", l.value());
                            }
                        }
                    }
                    return doc;
                });
    }
}

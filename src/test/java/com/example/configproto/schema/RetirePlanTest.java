package com.example.configproto.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.configproto.engine.SchemaDefinitionException;
import com.example.configproto.engine.SchemaRegistry;
import com.example.configproto.engine.VersionGoneException;
import com.example.configproto.engine.VersionLifecycle;
import com.example.configproto.engine.VersionPolicy;
import com.example.configproto.engine.VersionStatus;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** {@code retire}: eine neue Version legt fest, wann ältere enden. Der Status folgt allein aus Datum und Uhrzeit. */
class RetirePlanTest {

    private static final String V1 = "{\"version\":1,\"fields\":[{\"name\":\"name\",\"type\":\"string\"}]}";
    private static final String V2 = "{\"version\":2,\"fields\":[]}";
    private static final String V3 = version(3, """
            "olderThan":3,"deprecatedFrom":"2027-01-01T00:00:00Z","readOnlyFrom":"2027-03-01T00:00:00Z",
            "goneFrom":"2027-05-01T00:00:00Z\"""");

    private static String version(int number, String retire) {
        return "{\"version\":" + number + ",\"major\":true,\"fields\":[],\"retire\":{" + retire + "}}";
    }

    private static SchemaRegistry registry(String... definitions) {
        return new SchemaRegistry(SchemaJson.toVersions(Stream.of(definitions)
                .map(d -> SchemaJson.parse(d.getBytes(StandardCharsets.UTF_8))).toList()), List.of());
    }

    private static VersionLifecycle on(String date, Map<Integer, VersionPolicy> configured, String... definitions) {
        return new VersionLifecycle(registry(definitions), configured,
                Clock.fixed(instant(date), ZoneOffset.UTC));
    }

    private static Instant instant(String date) {
        return Instant.parse(date.length() > 10 ? date : date + "T00:00:00Z");
    }

    private static VersionStatus status(String date, int version, String... definitions) {
        return on(date, Map.of(), definitions).policy(version).status();
    }

    private static void assertRejected(String message, String... definitions) {
        assertThatThrownBy(() -> registry(definitions)).isInstanceOfSatisfying(SchemaDefinitionException.class,
                e -> assertThat(e.errors()).anySatisfy(error -> assertThat(error).contains(message)));
    }

    @Test
    void olderVersionsMoveThroughAllStates() {
        for (int old : List.of(1, 2)) {
            assertThat(status("2026-12-31", old, V1, V2, V3)).isEqualTo(VersionStatus.SUPPORTED);
            assertThat(status("2027-01-01", old, V1, V2, V3)).isEqualTo(VersionStatus.DEPRECATED);
            assertThat(status("2027-02-28T23:59:59Z", old, V1, V2, V3)).isEqualTo(VersionStatus.DEPRECATED);
            assertThat(status("2027-03-01", old, V1, V2, V3)).isEqualTo(VersionStatus.READ_ONLY);
            assertThat(status("2027-05-01", old, V1, V2, V3)).isEqualTo(VersionStatus.GONE);
        }
        assertThat(status("2030-01-01", 3, V1, V2, V3)).isEqualTo(VersionStatus.SUPPORTED);

        VersionLifecycle readOnly = on("2027-03-01", Map.of(), V1, V2, V3);
        assertThatCode(() -> readOnly.checkReadable(1)).doesNotThrowAnyException();
        assertThatThrownBy(() -> readOnly.checkWritable(1)).isInstanceOf(VersionGoneException.class);
        assertThat(readOnly.policy(1).deprecation()).isEqualTo(instant("2027-01-01"));
        assertThat(readOnly.policy(1).sunset()).isEqualTo(instant("2027-05-01"));
        assertThat(readOnly.supportedVersions()).containsExactly(3);
    }

    /** Dieselbe Instanz, ohne Neustart und ohne Hintergrundjob. */
    @Test
    void theStateFollowsTheClock() {
        Instant[] now = {instant("2027-01-01")};
        Clock clock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now[0];
            }
        };
        VersionLifecycle lifecycle = new VersionLifecycle(registry(V1, V2, V3), Map.of(), clock);

        assertThat(lifecycle.policy(1).status()).isEqualTo(VersionStatus.DEPRECATED);
        now[0] = instant("2027-06-01");
        assertThat(lifecycle.policy(1).status()).isEqualTo(VersionStatus.GONE);
    }

    @Test
    void theNewestPlanWins() {
        String postponed = version(4, "\"olderThan\":3,\"deprecatedFrom\":\"2027-04-01T00:00:00Z\",\"goneFrom\":\"2028-01-01T00:00:00Z\"");

        // aufgeschoben, sogar nachdem v1 schon abgeschaltet war
        assertThat(status("2027-06-01", 1, V1, V2, V3)).isEqualTo(VersionStatus.GONE);
        assertThat(status("2027-06-01", 1, V1, V2, V3, postponed)).isEqualTo(VersionStatus.DEPRECATED);
        assertThat(status("2028-01-01", 1, V1, V2, V3, postponed)).isEqualTo(VersionStatus.GONE);
        // einmal angekündigt bleibt angekündigt
        assertThat(status("2027-02-01", 1, V1, V2, V3, postponed)).isEqualTo(VersionStatus.DEPRECATED);
        // ein Plan nur für v1 ändert an v2 nichts
        String onlyV1 = postponed.replace("\"olderThan\":3", "\"olderThan\":2");
        assertThat(status("2027-06-01", 1, V1, V2, V3, onlyV1)).isEqualTo(VersionStatus.DEPRECATED);
        assertThat(status("2027-06-01", 2, V1, V2, V3, onlyV1)).isEqualTo(VersionStatus.GONE);
    }

    @Test
    void operationsMayPostponeOrTighten() {
        Map<Integer, VersionPolicy> later = Map.of(1, new VersionPolicy(VersionStatus.SUPPORTED, null,
                instant("2027-09-01"), instant("2027-12-01")));
        assertThat(on("2027-06-01", later, V1, V2, V3).policy(1).status()).isEqualTo(VersionStatus.DEPRECATED);
        assertThat(on("2027-06-01", later, V1, V2, V3).policy(2).status()).isEqualTo(VersionStatus.GONE);
        assertThat(on("2027-12-01", later, V1, V2, V3).policy(1).status()).isEqualTo(VersionStatus.GONE);

        Map<Integer, VersionPolicy> now = Map.of(1, VersionPolicy.of(VersionStatus.READ_ONLY));
        assertThat(on("2027-01-02", now, V1, V2, V3).policy(1).status()).isEqualTo(VersionStatus.READ_ONLY);

        // Ende vor Beginn der Nur-Lesen-Phase: die Phase entfällt
        Map<Integer, VersionPolicy> earlier = Map.of(1, new VersionPolicy(VersionStatus.SUPPORTED, null, null, instant("2027-02-01")));
        assertThat(on("2027-01-02", earlier, V1, V2, V3).policy(1).readOnlyFrom()).isNull();
        assertThat(on("2027-02-01", earlier, V1, V2, V3).policy(1).status()).isEqualTo(VersionStatus.GONE);
    }

    @Test
    void supportedFromStaysFinal() {
        String cut = "{\"version\":4,\"major\":true,\"fields\":[],\"supportedFrom\":2,\"retire\":{\"olderThan\":4,"
                + "\"deprecatedFrom\":\"2027-01-01T00:00:00Z\",\"goneFrom\":\"2029-01-01T00:00:00Z\"}}";
        Map<Integer, VersionPolicy> later = Map.of(1, new VersionPolicy(VersionStatus.SUPPORTED, null, null, instant("2030-01-01")));
        VersionLifecycle lifecycle = on("2027-01-02", later, V1, V2, V3, cut);

        assertThat(lifecycle.policy(1).status()).isEqualTo(VersionStatus.GONE);
        assertThat(lifecycle.policy(1).sunset()).as("kein Ende in der Zukunft, wenn es schon vorbei ist").isNull();
        assertThat(lifecycle.policy(2).status()).isEqualTo(VersionStatus.DEPRECATED);
    }

    @Test
    void theNewestVersionCannotHaveAnEnd() {
        assertThatThrownBy(() -> on("2027-01-01", Map.of(2, new VersionPolicy(VersionStatus.SUPPORTED,
                instant("2027-01-01"), null, instant("2028-01-01"))), V1, V2))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("v2");
        assertRejected("v3.retire.olderThan", V1, V2, version(3, "\"olderThan\":4,\"deprecatedFrom\":\"2027-01-01T00:00:00Z\""));
    }

    @Test
    void mistakesInThePlanAreReported() {
        String date = "\"deprecatedFrom\":\"2027-01-01T00:00:00Z\"";
        assertRejected("olderThan", V1, V2, version(3, date));
        assertRejected("olderThan", V1, V2, version(3, "\"olderThan\":1," + date));
        assertRejected("deprecatedFrom", V1, V2, version(3, "\"olderThan\":3"));
        assertRejected("goneFrom", V1, V2, version(3, "\"olderThan\":3," + date + ",\"goneFrom\":\"1.5.2027\""));
        assertRejected("goneForm", V1, V2, version(3, "\"olderThan\":3," + date + ",\"goneForm\":\"2027-05-01T00:00:00Z\""));
        assertRejected("Reihenfolge", V1, V2, version(3, "\"olderThan\":3," + date
                + ",\"readOnlyFrom\":\"2027-05-01T00:00:00Z\",\"goneFrom\":\"2027-03-01T00:00:00Z\""));
        assertRejected("Reihenfolge", V1, V2, version(3, "\"olderThan\":3," + date + ",\"goneFrom\":\"2026-03-01T00:00:00Z\""));
        assertRejected("retire", V1, "{\"version\":2,\"fields\":[],\"retire\":true}");
    }
}

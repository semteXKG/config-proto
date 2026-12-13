package com.example.configproto.engine;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Status einer Version und die Zeitpunkte dazu, jeder optional. Vorgegeben ist der Status, der mindestens gilt; was
 * {@link VersionLifecycle#policy} liefert, berücksichtigt auch die erreichten Zeitpunkte.
 *
 * @param deprecation  seit bzw. ab wann die Version veraltet ist
 * @param readOnlyFrom ab wann Schreiben endet
 * @param sunset       ab wann auch Lesen endet
 */
public record VersionPolicy(VersionStatus status, Instant deprecation, Instant readOnlyFrom, Instant sunset) {

    public static final VersionPolicy SUPPORTED = of(VersionStatus.SUPPORTED);

    public VersionPolicy {
        Objects.requireNonNull(status, "status");
    }

    public static VersionPolicy of(VersionStatus status) {
        return new VersionPolicy(status, null, null, null);
    }

    /** Ob Clients dieser Version etwas bevorsteht, das angekündigt gehört. */
    public boolean needsAnnouncement() {
        return status == VersionStatus.DEPRECATED || status == VersionStatus.READ_ONLY
                || readOnlyFrom != null || sunset != null;
    }

    /** Ob die vorhandenen Zeitpunkte in der Reihenfolge der Phasen liegen; gleichzeitig ist erlaubt. */
    public boolean isInOrder() {
        List<Instant> given = Stream.of(deprecation, readOnlyFrom, sunset).filter(Objects::nonNull).toList();
        return given.equals(given.stream().sorted().toList());
    }
}

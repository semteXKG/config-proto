package com.example.configproto.engine;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Entscheidet anhand des Versionsstatus, ob gelesen bzw. geschrieben werden darf. Der Status wird bei jedem Aufruf aus
 * Uhrzeit und Zeitpunkten bestimmt, es gibt keinen Hintergrundjob, der etwas umschalten müsste. Es gilt:
 *
 * <ol>
 *   <li>Was das Schema mit {@code supportedFrom} abschaltet, ist GONE.</li>
 *   <li>Zeitpunkte der Betriebskonfiguration gehen denen aus {@link RetirePlan} vor, einzeln je Zeitpunkt.</li>
 *   <li>Betreffen mehrere Pläne eine Version, zählt der neueste. Nur der Beginn der Ankündigung bleibt der früheste.</li>
 *   <li>Der Status der Betriebskonfiguration gilt mindestens, erreichte Zeitpunkte können ihn nur verschärfen.</li>
 * </ol>
 */
public final class VersionLifecycle {

    private final SchemaRegistry registry;
    private final Map<Integer, VersionPolicy> policies;
    private final Clock clock;

    public VersionLifecycle(SchemaRegistry registry, Map<Integer, VersionPolicy> policies) {
        this(registry, policies, Clock.systemUTC());
    }

    /** @param policies Betriebskonfiguration; nicht genannte Versionen sind SUPPORTED */
    public VersionLifecycle(SchemaRegistry registry, Map<Integer, VersionPolicy> policies, Clock clock) {
        this.registry = registry;
        this.policies = Map.copyOf(policies);
        this.clock = clock;
        this.policies.keySet().forEach(registry::version);
        VersionPolicy latest = this.policies.getOrDefault(registry.latestVersion(), VersionPolicy.SUPPORTED);
        if (latest.status() == VersionStatus.READ_ONLY || latest.status() == VersionStatus.GONE) {
            throw new IllegalArgumentException("Die neueste Version v" + registry.latestVersion()
                    + " kann nicht " + latest.status() + " sein");
        }
        if (latest.readOnlyFrom() != null || latest.sunset() != null) {
            throw new IllegalArgumentException("Die neueste Version v" + registry.latestVersion()
                    + " kann kein Ende haben, danach ginge gar nichts mehr");
        }
    }

    /** Was jetzt gerade gilt. */
    public VersionPolicy policy(int k) {
        registry.version(k);
        VersionPolicy planned = planned(k);
        Instant now = clock.instant();
        VersionStatus status = planned.status();
        if (reached(planned.sunset(), now) || k < registry.supportedFrom()) {
            status = VersionStatus.GONE;
        } else if (reached(planned.readOnlyFrom(), now)) {
            status = atLeast(status, VersionStatus.READ_ONLY);
        } else if (reached(planned.deprecation(), now)) {
            status = atLeast(status, VersionStatus.DEPRECATED);
        }
        if (status == VersionStatus.GONE) {
            // Ein Ende in der Zukunft wäre falsch, wenn es schon vorbei ist.
            return new VersionPolicy(status, planned.deprecation(), null,
                    reached(planned.sunset(), now) ? planned.sunset() : null);
        }
        return new VersionPolicy(status, planned.deprecation(), planned.readOnlyFrom(), planned.sunset());
    }

    private VersionPolicy planned(int k) {
        VersionPolicy configured = policies.getOrDefault(k, VersionPolicy.SUPPORTED);
        List<RetirePlan> plans = registry.versions().stream().map(SchemaVersion::retire).filter(Objects::nonNull)
                .filter(plan -> k < plan.olderThan()).toList();
        if (plans.isEmpty()) {
            return configured;
        }
        RetirePlan newest = plans.get(plans.size() - 1);
        Instant announced = plans.stream().map(RetirePlan::deprecatedFrom).min(Instant::compareTo).orElseThrow();
        Instant sunset = firstNonNull(configured.sunset(), newest.goneFrom());
        Instant readOnlyFrom = firstNonNull(configured.readOnlyFrom(), newest.readOnlyFrom());
        if (sunset != null && readOnlyFrom != null && !readOnlyFrom.isBefore(sunset)) {
            readOnlyFrom = null; // aus zwei Quellen zusammengesetzt: die Phase entfällt
        }
        return new VersionPolicy(configured.status(), firstNonNull(configured.deprecation(), announced), readOnlyFrom,
                sunset);
    }

    private static boolean reached(Instant when, Instant now) {
        return when != null && !now.isBefore(when);
    }

    private static VersionStatus atLeast(VersionStatus status, VersionStatus minimum) {
        return status.compareTo(minimum) >= 0 ? status : minimum;
    }

    private static Instant firstNonNull(Instant first, Instant second) {
        return first != null ? first : second;
    }

    /** Versionen, in denen gerade gelesen und geschrieben werden kann. */
    public List<Integer> supportedVersions() {
        return registry.versions().stream().map(SchemaVersion::number)
                .filter(k -> policy(k).status().compareTo(VersionStatus.READ_ONLY) < 0).toList();
    }

    public void checkReadable(int k) {
        VersionStatus status = policy(k).status();
        if (status == VersionStatus.GONE) {
            throw new VersionGoneException(k, status);
        }
    }

    public void checkWritable(int k) {
        VersionStatus status = policy(k).status();
        if (status == VersionStatus.READ_ONLY || status == VersionStatus.GONE) {
            throw new VersionGoneException(k, status);
        }
    }
}

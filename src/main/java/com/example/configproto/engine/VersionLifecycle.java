package com.example.configproto.engine;

import java.util.Map;

/** Entscheidet anhand des Versionsstatus, ob gelesen bzw. geschrieben werden darf. */
public final class VersionLifecycle {

    private final SchemaRegistry registry;
    private final Map<Integer, VersionPolicy> policies;

    public VersionLifecycle(SchemaRegistry registry, Map<Integer, VersionPolicy> policies) {
        this.registry = registry;
        this.policies = Map.copyOf(policies);
        this.policies.keySet().forEach(registry::version);
        VersionStatus latest = policy(registry.latestVersion()).status();
        if (latest == VersionStatus.READ_ONLY || latest == VersionStatus.GONE) {
            throw new IllegalArgumentException("Die neueste Version v" + registry.latestVersion()
                    + " kann nicht " + latest + " sein");
        }
    }

    public VersionPolicy policy(int k) {
        registry.version(k);
        return policies.getOrDefault(k, VersionPolicy.SUPPORTED);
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

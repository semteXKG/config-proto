package com.example.configproto.engine;

import java.time.Instant;
import java.util.Objects;

/** Betriebsstatus einer Version. {@code deprecation}/{@code sunset} sind optional. */
public record VersionPolicy(VersionStatus status, Instant deprecation, Instant sunset) {

    public static final VersionPolicy SUPPORTED = new VersionPolicy(VersionStatus.SUPPORTED, null, null);

    public VersionPolicy {
        Objects.requireNonNull(status, "status");
    }
}

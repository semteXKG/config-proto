package com.example.configproto.engine;

/** Lebenszyklus einer Schema-Version: {@code SUPPORTED → DEPRECATED → READ_ONLY → GONE}. */
public enum VersionStatus { SUPPORTED, DEPRECATED, READ_ONLY, GONE }

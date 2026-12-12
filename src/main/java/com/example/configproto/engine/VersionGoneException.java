package com.example.configproto.engine;

/** Version ist für diese Operation nicht (mehr) zugelassen (HTTP 410). */
public class VersionGoneException extends ConfigException {

    private final int version;
    private final VersionStatus status;

    public VersionGoneException(int version, VersionStatus status) {
        super("Schema-Version v" + version + " ist " + status
                + (status == VersionStatus.READ_ONLY ? " – Schreiben nicht mehr möglich" : " – nicht mehr unterstützt"));
        this.version = version;
        this.status = status;
    }

    public int version() {
        return version;
    }

    public VersionStatus status() {
        return status;
    }
}

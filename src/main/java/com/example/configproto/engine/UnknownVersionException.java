package com.example.configproto.engine;

/** Version ist nicht registriert: älter als das Support-Fenster (410) oder neuer als die neueste (400). */
public class UnknownVersionException extends ConfigException {

    private final int version;
    private final boolean tooNew;

    public UnknownVersionException(int version, boolean tooNew) {
        super(tooNew ? "Schema-Version v" + version + " gibt es nicht"
                : "Schema-Version v" + version + " liegt außerhalb des Support-Fensters");
        this.version = version;
        this.tooNew = tooNew;
    }

    public int version() {
        return version;
    }

    public boolean tooNew() {
        return tooNew;
    }
}

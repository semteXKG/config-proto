package com.example.configproto.engine;

/** Basis aller fachlichen Engine-Fehler. Die API bildet die Unterklassen auf HTTP-Statuscodes ab. */
public abstract class ConfigException extends RuntimeException {

    protected ConfigException(String message) {
        super(message);
    }
}

package com.example.configproto.api;

/** Die Schema-Version gibt es schon → 409. */
public class SchemaExistsException extends RuntimeException {

    public SchemaExistsException(String message) {
        super(message);
    }
}

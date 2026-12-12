package com.example.configproto.api;

/** If-Match verweist auf keine bekannte Revision (HTTP 412). */
public class PreconditionFailedException extends RuntimeException {

    public PreconditionFailedException(String message) {
        super(message);
    }
}

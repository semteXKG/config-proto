package com.example.configproto.store;

public class ConfigNotFoundException extends RuntimeException {

    public ConfigNotFoundException(String id) {
        super("Config " + id + " existiert nicht");
    }
}

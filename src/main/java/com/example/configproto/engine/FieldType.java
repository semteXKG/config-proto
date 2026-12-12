package com.example.configproto.engine;

import java.util.List;

/** Typen, die ein Feld haben kann. Verschachtelte Objekte deklarieren ihre Felder selbst. */
public sealed interface FieldType {

    record StringType() implements FieldType {
    }

    record IntType() implements FieldType {
    }

    record EnumType(List<String> values) implements FieldType {
        public EnumType {
            values = List.copyOf(values);
        }
    }

    record ObjectType(List<FieldDeclaration> fields) implements FieldType {
        public ObjectType {
            fields = List.copyOf(fields);
        }
    }

    record ArrayType(FieldType element) implements FieldType {
    }

    FieldType STRING = new StringType();
    FieldType INT = new IntType();

    static EnumType enumOf(String... values) {
        return new EnumType(List.of(values));
    }

    static ObjectType object(FieldDeclaration... fields) {
        return new ObjectType(List.of(fields));
    }

    static ArrayType arrayOf(FieldType element) {
        return new ArrayType(element);
    }
}

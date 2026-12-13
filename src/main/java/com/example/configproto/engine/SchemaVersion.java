package com.example.configproto.engine;

import java.util.List;
import java.util.Optional;

/**
 * Eine Schema-Version mit allen in ihr sichtbaren Feldern.
 *
 * @param migration     Umrechnungen gegenüber der vorigen Version, die sich nicht aus den Feldern ergeben
 * @param supportedFrom älteste Version, die ab dieser noch unterstützt wird; {@code null}, wenn sich daran nichts ändert
 * @param retire        geplantes Ende älterer Versionen; {@code null}, wenn diese Version keines festlegt
 */
public record SchemaVersion(int number, boolean major, List<FieldDeclaration> fields, MigrationSteps migration,
                            Integer supportedFrom, RetirePlan retire) {

    public SchemaVersion {
        fields = List.copyOf(fields);
    }

    public SchemaVersion(int number, boolean major, List<FieldDeclaration> fields) {
        this(number, major, fields, MigrationSteps.NONE, null, null);
    }

    public Optional<FieldDeclaration> field(String name) {
        return fields.stream().filter(f -> f.name().equals(name)).findFirst();
    }

    public boolean has(String name) {
        return field(name).isPresent();
    }
}

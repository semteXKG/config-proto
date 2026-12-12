package com.example.configproto.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.function.UnaryOperator;

/**
 * Lens zwischen Version {@code fromVersion} und {@code fromVersion + 1}.
 *
 * <p>Nur für Felder nötig, die echte Logik brauchen. Entfernen, Umbenennen und Enum-Mapping leitet die Engine aus
 * den Deklarationen ab ({@link DeclaredMigration}) und führt sie nach dieser Migration aus.
 *
 * <p>Vertrag: rein (keine Zufallswerte, keine Zeitstempel, kein I/O), verändert das Eingabedokument nie und
 * ist nach Release unveränderlich.
 */
public interface Migration {

    int fromVersion();

    default int toVersion() {
        return fromVersion() + 1;
    }

    ObjectNode up(ObjectNode doc);

    ObjectNode down(ObjectNode doc);

    static Migration of(int fromVersion, UnaryOperator<ObjectNode> up, UnaryOperator<ObjectNode> down) {
        return new Migration() {
            @Override
            public int fromVersion() {
                return fromVersion;
            }

            @Override
            public ObjectNode up(ObjectNode doc) {
                return up.apply(doc);
            }

            @Override
            public ObjectNode down(ObjectNode doc) {
                return down.apply(doc);
            }
        };
    }
}

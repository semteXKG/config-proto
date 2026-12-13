package com.example.configproto.engine;

import java.time.Instant;

/**
 * Geplantes Ende älterer Versionen, festgelegt von einer neueren. Anders als {@code supportedFrom} lässt es sich
 * verschieben, deshalb muss die neuere Version bis dahin weiter in die alten umrechenbar sein.
 *
 * @param olderThan      betrifft alle Versionen davor
 * @param deprecatedFrom ab wann das Ende angekündigt wird
 * @param readOnlyFrom   ab wann nur noch gelesen werden kann; {@code null}, wenn diese Phase entfällt
 * @param goneFrom       ab wann auch Lesen endet; {@code null}, solange das offen ist
 */
public record RetirePlan(int olderThan, Instant deprecatedFrom, Instant readOnlyFrom, Instant goneFrom) {
}

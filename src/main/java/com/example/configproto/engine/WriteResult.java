package com.example.configproto.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;

/**
 * Ergebnis eines Writes.
 *
 * @param document          neuer (bzw. bei No-op unveränderter) Stand in der neuesten Version
 * @param noOp              {@code true}: keine neue Revision anlegen
 * @param delta             das berechnete Delta in vN
 * @param resolvedConflicts Konflikte, die per STORED_WINS/CLIENT_WINS aufgelöst wurden
 */
public record WriteResult(ObjectNode document, boolean noOp, List<Op> delta, List<Conflict> resolvedConflicts) {

    public WriteResult {
        delta = List.copyOf(delta);
        resolvedConflicts = List.copyOf(resolvedConflicts);
    }
}

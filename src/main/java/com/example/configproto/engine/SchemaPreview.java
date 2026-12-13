package com.example.configproto.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;

/**
 * Was eine neue Version aus einem gespeicherten Dokument machen würde.
 *
 * @param before        Sicht der bisher neuesten Version
 * @param after         Sicht der neuen Version, {@code null} wenn die Umrechnung scheitert
 * @param problems      weshalb die Version wegen dieses Dokuments abgelehnt würde
 * @param olderVersions Folgen für ältere Clients; leer, wenn es {@code problems} gibt
 */
public record SchemaPreview(ObjectNode before, ObjectNode after, List<Violation> problems,
                            List<OlderVersion> olderVersions) {

    /**
     * @param changes was Clients dieser Version danach anders sehen als jetzt
     * @param error   weshalb sie das Dokument danach gar nicht lesen könnten, sonst {@code null}
     */
    public record OlderVersion(int version, List<Op> changes, Violation error) {
    }

    /**
     * @param from     Pipeline bis zur bisher neuesten Version
     * @param to       Pipeline mit der neuen Version
     * @param versions ältere Versionen, die nach dem Hochladen noch lesen dürfen
     */
    public static SchemaPreview of(WritePipeline from, WritePipeline to, JsonNode stored, List<Integer> versions) {
        List<Violation> problems = new ArrayList<>();
        ObjectNode lifted = SchemaUpgrade.lift(from, to, stored, problems);
        ObjectNode before = from.view(stored, from.registry().latestVersion());
        ObjectNode after = !problems.isEmpty() && lifted.isEmpty() ? null : to.view(lifted, to.registry().latestVersion());
        List<OlderVersion> older = problems.isEmpty()
                ? versions.stream().map(k -> older(from, to, stored, lifted, k)).toList() : List.of();
        return new SchemaPreview(before, after, List.copyOf(problems), older);
    }

    private static OlderVersion older(WritePipeline from, WritePipeline to, JsonNode stored, JsonNode lifted, int k) {
        ObjectNode after;
        try {
            after = to.view(lifted, k);
        } catch (MigrationException e) {
            return new OlderVersion(k, List.of(), e.violation());
        }
        try {
            return new OlderVersion(k, JsonDiff.diff(from.view(stored, k), after), null);
        } catch (MigrationException e) {
            return new OlderVersion(k, List.of(), null); // war bisher nicht lesbar und wird es jetzt
        }
    }
}

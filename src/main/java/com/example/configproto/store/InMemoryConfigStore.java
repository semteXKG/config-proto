package com.example.configproto.store;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * In-Memory-Store mit begrenzter Revisionshistorie pro Config. Revisionen werden ab 1 gezählt und dienen als
 * ETag. Dokumente werden beim Speichern und Herausgeben kopiert.
 */
public final class InMemoryConfigStore {

    public record Revision(long number, JsonNode document) {
        public Revision {
            document = document.deepCopy();
        }

        @Override
        public JsonNode document() {
            return document.deepCopy();
        }
    }

    public record Created(String id, Revision revision) {
    }

    private final int historyLimit;
    private final Map<String, Deque<Revision>> configs = new HashMap<>();
    private long nextId = 1;

    public InMemoryConfigStore(int historyLimit) {
        if (historyLimit < 1) {
            throw new IllegalArgumentException("historyLimit muss mindestens 1 sein");
        }
        this.historyLimit = historyLimit;
    }

    public synchronized Created create(JsonNode document) {
        String id = "cfg-" + nextId++;
        Revision first = new Revision(1, document);
        Deque<Revision> history = new ArrayDeque<>();
        history.addLast(first);
        configs.put(id, history);
        return new Created(id, first);
    }

    public synchronized Optional<Revision> current(String id) {
        Deque<Revision> history = configs.get(id);
        return history == null ? Optional.empty() : Optional.of(history.peekLast());
    }

    /** Revision aus der Historie; leer, wenn unbekannt oder bereits aus der Historie gefallen. */
    public synchronized Optional<Revision> revision(String id, long number) {
        Deque<Revision> history = configs.get(id);
        if (history == null) {
            return Optional.empty();
        }
        return history.stream().filter(r -> r.number() == number).findFirst();
    }

    /** Hängt eine neue Revision an; {@code expectedCurrent} sichert gegen verlorene Updates ab. */
    public synchronized Revision append(String id, long expectedCurrent, JsonNode document) {
        Deque<Revision> history = configs.get(id);
        if (history == null) {
            throw new ConfigNotFoundException(id);
        }
        long current = history.peekLast().number();
        if (current != expectedCurrent) {
            throw new IllegalStateException("Revision von " + id + " ist " + current + ", erwartet " + expectedCurrent);
        }
        Revision next = new Revision(current + 1, document);
        history.addLast(next);
        while (history.size() > historyLimit) {
            history.removeFirst();
        }
        return next;
    }
}

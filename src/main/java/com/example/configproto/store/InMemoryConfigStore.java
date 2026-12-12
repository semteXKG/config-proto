package com.example.configproto.store;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * In-Memory-Store mit begrenzter Revisionshistorie pro Config. Revisionen werden ab 1 gezählt und dienen als
 * ETag. Dokumente werden beim Speichern und Herausgeben kopiert.
 */
public final class InMemoryConfigStore {

    /** @param writtenBy Schema-Version des Clients, der diese Revision geschrieben hat */
    public record Revision(long number, JsonNode document, int writtenBy, Instant writtenAt) {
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
    private final Map<String, Deque<Revision>> configs = new LinkedHashMap<>();
    private long nextId = 1;

    public InMemoryConfigStore(int historyLimit) {
        if (historyLimit < 1) {
            throw new IllegalArgumentException("historyLimit muss mindestens 1 sein");
        }
        this.historyLimit = historyLimit;
    }

    public synchronized Created create(JsonNode document, int writtenBy) {
        String id = "cfg-" + nextId++;
        Revision first = new Revision(1, document, writtenBy, Instant.now());
        Deque<Revision> history = new ArrayDeque<>();
        history.addLast(first);
        configs.put(id, history);
        return new Created(id, first);
    }

    public synchronized Optional<Revision> current(String id) {
        Deque<Revision> history = configs.get(id);
        return history == null ? Optional.empty() : Optional.of(history.peekLast());
    }

    /** Alle Config-IDs in der Reihenfolge, in der sie angelegt wurden. */
    public synchronized List<String> ids() {
        return List.copyOf(configs.keySet());
    }

    /** Alle noch vorgehaltenen Revisionen, älteste zuerst; leer, wenn die Config nicht existiert. */
    public synchronized List<Revision> history(String id) {
        Deque<Revision> history = configs.get(id);
        return history == null ? List.of() : List.copyOf(history);
    }

    /** Revision aus der Historie; leer, wenn unbekannt oder bereits aus der Historie gefallen. */
    public synchronized Optional<Revision> revision(String id, long number) {
        Deque<Revision> history = configs.get(id);
        if (history == null) {
            return Optional.empty();
        }
        return history.stream().filter(r -> r.number() == number).findFirst();
    }

    /**
     * Ersetzt den Inhalt aller Revisionen; Nummern, Autor und Zeit bleiben. Liefert {@code f} für eine alte Revision
     * nichts, fällt sie samt allen noch älteren aus der Historie, als wäre das Limit erreicht. Für eine aktuelle
     * Revision ist das ein Fehler. Wirft {@code f}, ändert sich nichts.
     *
     * @return Configs mit gekürzter Historie
     */
    public synchronized List<String> transformAll(Function<JsonNode, Optional<? extends JsonNode>> f) {
        Map<String, Deque<Revision>> next = new LinkedHashMap<>();
        List<String> shortened = new ArrayList<>();
        configs.forEach((id, history) -> {
            Deque<Revision> kept = new ArrayDeque<>();
            for (Iterator<Revision> newestFirst = history.descendingIterator(); newestFirst.hasNext(); ) {
                Revision r = newestFirst.next();
                Optional<? extends JsonNode> document = f.apply(r.document());
                if (document.isEmpty()) {
                    break;
                }
                kept.addFirst(new Revision(r.number(), document.get(), r.writtenBy(), r.writtenAt()));
            }
            if (kept.isEmpty()) {
                throw new IllegalStateException("Aktuelle Revision von " + id + " lässt sich nicht umwandeln");
            }
            if (kept.size() < history.size()) {
                shortened.add(id);
            }
            next.put(id, kept);
        });
        configs.putAll(next);
        return shortened;
    }

    /** Hängt eine neue Revision an; {@code expectedCurrent} sichert gegen verlorene Updates ab. */
    public synchronized Revision append(String id, long expectedCurrent, JsonNode document, int writtenBy) {
        Deque<Revision> history = configs.get(id);
        if (history == null) {
            throw new ConfigNotFoundException(id);
        }
        long current = history.peekLast().number();
        if (current != expectedCurrent) {
            throw new IllegalStateException("Revision von " + id + " ist " + current + ", erwartet " + expectedCurrent);
        }
        Revision next = new Revision(current + 1, document, writtenBy, Instant.now());
        history.addLast(next);
        while (history.size() > historyLimit) {
            history.removeFirst();
        }
        return next;
    }
}

package com.example.configproto.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Textvorlage für abgeleitete Felder, z.B. {@code http://{host}[:{port}]}.
 *
 * <p>{@code {feld}} wird durch den Wert ersetzt. Ein Teil in eckigen Klammern entfällt, wenn einer seiner
 * Platzhalter keinen Wert hat; fehlt ein Wert außerhalb davon, ergibt die Vorlage nichts. {@code \} hebt die
 * Sonderbedeutung des nächsten Zeichens auf. Optionale Teile lassen sich nicht schachteln.
 */
public record Template(String text, List<Part> parts) {

    /** Abwechselnd fester Text und Platzhalter. */
    public record Part(boolean optional, List<Token> tokens) {
        public Part {
            tokens = List.copyOf(tokens);
        }
    }

    public record Token(boolean placeholder, String value) {
    }

    public Template {
        parts = List.copyOf(parts);
    }

    /** @throws IllegalArgumentException wenn die Vorlage nicht wohlgeformt ist oder keinen Platzhalter enthält */
    public static Template parse(String text) {
        List<Part> parts = new ArrayList<>();
        List<Token> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean optional = false;
        boolean placeholder = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') {
                if (++i == text.length()) {
                    throw malformed(text, "endet mit \\");
                }
                current.append(text.charAt(i));
            } else if (placeholder) {
                if (c == '}') {
                    if (current.isEmpty()) {
                        throw malformed(text, "leerer Platzhalter {}");
                    }
                    tokens.add(new Token(true, take(current)));
                    placeholder = false;
                } else if (c == '{' || c == '[' || c == ']') {
                    throw malformed(text, "'" + c + "' in einem Platzhalter");
                } else {
                    current.append(c);
                }
            } else if (c == '{') {
                flush(tokens, current);
                placeholder = true;
            } else if (c == '[' && !optional) {
                flush(tokens, current);
                endPart(parts, tokens, false);
                optional = true;
            } else if (c == ']' && optional) {
                flush(tokens, current);
                if (tokens.stream().noneMatch(Token::placeholder)) {
                    throw malformed(text, "optionaler Teil ohne Platzhalter");
                }
                endPart(parts, tokens, true);
                optional = false;
            } else if (c == '}' || c == '[' || c == ']') {
                throw malformed(text, "'" + c + "' an unerwarteter Stelle");
            } else {
                current.append(c);
            }
        }
        if (placeholder || optional) {
            throw malformed(text, "Klammer nicht geschlossen");
        }
        flush(tokens, current);
        endPart(parts, tokens, false);
        Template template = new Template(text, parts);
        if (template.sources().isEmpty()) {
            throw malformed(text, "kein Platzhalter, dafür gibt es default");
        }
        return template;
    }

    /** Felder, aus denen die Vorlage ihren Wert bildet. */
    public List<String> sources() {
        return parts.stream().flatMap(p -> p.tokens().stream())
                .filter(Token::placeholder).map(Token::value).distinct().toList();
    }

    public Optional<String> render(ObjectNode doc) {
        StringBuilder out = new StringBuilder();
        boolean anyValue = false;
        for (Part part : parts) {
            StringBuilder text = new StringBuilder();
            boolean complete = true;
            boolean hasValue = false;
            for (Token token : part.tokens()) {
                if (!token.placeholder()) {
                    text.append(token.value());
                    continue;
                }
                JsonNode value = doc.get(token.value());
                if (value == null || value.isNull()) {
                    complete = false;
                } else {
                    hasValue = true;
                    text.append(value.asText());
                }
            }
            if (complete) {
                out.append(text);
                anyValue |= hasValue;
            } else if (!part.optional()) {
                return Optional.empty();
            }
        }
        return anyValue ? Optional.of(out.toString()) : Optional.empty();
    }

    private static void flush(List<Token> tokens, StringBuilder literal) {
        if (!literal.isEmpty()) {
            tokens.add(new Token(false, take(literal)));
        }
    }

    private static void endPart(List<Part> parts, List<Token> tokens, boolean optional) {
        if (!tokens.isEmpty()) {
            parts.add(new Part(optional, tokens));
            tokens.clear();
        }
    }

    private static String take(StringBuilder text) {
        String value = text.toString();
        text.setLength(0);
        return value;
    }

    private static IllegalArgumentException malformed(String text, String reason) {
        return new IllegalArgumentException("Vorlage '" + text + "': " + reason);
    }
}

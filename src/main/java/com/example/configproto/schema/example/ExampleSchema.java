package com.example.configproto.schema.example;

import static com.example.configproto.engine.FieldDeclaration.field;
import static com.example.configproto.engine.FieldType.INT;
import static com.example.configproto.engine.FieldType.STRING;
import static com.example.configproto.engine.FieldType.arrayOf;
import static com.example.configproto.engine.FieldType.enumOf;

import com.example.configproto.engine.DownSpec.DownKind;
import com.example.configproto.engine.FieldDeclaration;
import com.example.configproto.engine.FieldType;
import com.example.configproto.engine.Json;
import com.example.configproto.engine.Migration;
import com.example.configproto.engine.SchemaRegistry;
import com.example.configproto.engine.SchemaVersion;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Map;

/**
 * Beispiel-Schema v1–v3 aus SPEC.md.
 *
 * <ul>
 *   <li>v1: name (required), host, port, mode (fast|safe)</li>
 *   <li>v2: + timeoutMs (default 5000), + labels ({id,key,value}[], default [])</li>
 *   <li>v3 (major): host+port → url (derived, down lossy), mode → profile (PERF|SAFE)</li>
 * </ul>
 */
public final class ExampleSchema {

    private static final Map<String, String> MODE_TO_PROFILE = Map.of("fast", "PERF", "safe", "SAFE");
    private static final Map<String, String> PROFILE_TO_MODE = Map.of("PERF", "fast", "SAFE", "safe");

    public static final FieldDeclaration NAME = field("name", STRING).required().build();
    public static final FieldDeclaration HOST = field("host", STRING).build();
    public static final FieldDeclaration PORT = field("port", INT).build();
    public static final FieldDeclaration MODE = field("mode", enumOf("fast", "safe")).build();

    public static final FieldDeclaration TIMEOUT_MS = field("timeoutMs", INT).since(2)
            .optional()
            .defaultStatic(5000)
            .materializeDefault(false)
            .down(DownKind.DROP, "entfernen")
            .build();

    public static final FieldType LABEL = FieldType.object(
            field("id", STRING).since(2).required().build(),
            field("key", STRING).since(2).required().build(),
            field("value", STRING).since(2).build());

    public static final FieldDeclaration LABELS = field("labels", arrayOf(LABEL)).since(2)
            .optional()
            .defaultStatic(Json.array())
            .materializeDefault(false)
            .down(DownKind.DROP, "entfernen")
            .build();

    public static final FieldDeclaration URL = field("url", STRING).since(3)
            .optional()
            .defaultDerived("http://{host}:{port}, nur wenn nicht gesetzt", "host", "port")
            .replaces("host", "port")
            .down(DownKind.LOSSY, "url parsen nach host/port; Schema, Pfad und Query gehen verloren")
            .build();

    public static final FieldDeclaration PROFILE = field("profile", enumOf("PERF", "SAFE")).since(3)
            .optional()
            .replaces("mode")
            .down(DownKind.MAP, "PERF→fast, SAFE→safe")
            .enumDownMapping(PROFILE_TO_MODE)
            .build();

    private ExampleSchema() {
    }

    public static SchemaRegistry registry() {
        return new SchemaRegistry(versions(), migrations());
    }

    public static List<SchemaVersion> versions() {
        return List.of(
                new SchemaVersion(1, true, List.of(NAME, HOST, PORT, MODE)),
                new SchemaVersion(2, false, List.of(NAME, HOST, PORT, MODE, TIMEOUT_MS, LABELS)),
                new SchemaVersion(3, true, List.of(NAME, URL, PROFILE, TIMEOUT_MS, LABELS)));
    }

    public static List<Migration> migrations() {
        return List.of(
                Migration.of(1, ExampleSchema::v1ToV2, ExampleSchema::v2ToV1),
                Migration.of(2, ExampleSchema::v2ToV3, ExampleSchema::v3ToV2));
    }

    static ObjectNode v1ToV2(ObjectNode doc) {
        // Neue Felder werden nicht materialisiert (materializeDefault: false).
        return doc.deepCopy();
    }

    static ObjectNode v2ToV1(ObjectNode doc) {
        ObjectNode d = doc.deepCopy();
        d.remove("timeoutMs");
        d.remove("labels");
        return d;
    }

    static ObjectNode v2ToV3(ObjectNode doc) {
        ObjectNode d = doc.deepCopy();
        JsonNode host = d.remove("host");
        JsonNode port = d.remove("port");
        if (!d.has("url") && present(host)) {
            d.put("url", "http://" + host.asText() + (present(port) ? ":" + port.asText() : ""));
        }
        JsonNode mode = d.remove("mode");
        if (present(mode)) {
            String profile = MODE_TO_PROFILE.get(mode.asText());
            if (profile == null) {
                throw new IllegalArgumentException("mode '" + mode.asText() + "' hat kein Mapping nach profile");
            }
            d.put("profile", profile);
        }
        return d;
    }

    static ObjectNode v3ToV2(ObjectNode doc) {
        ObjectNode d = doc.deepCopy();
        JsonNode url = d.remove("url");
        if (present(url)) {
            try {
                URI uri = new URI(url.asText());
                if (uri.getHost() != null) {
                    d.put("host", uri.getHost());
                }
                if (uri.getPort() >= 0) {
                    d.put("port", uri.getPort());
                }
            } catch (URISyntaxException e) {
                // Als lossy deklariert: eine nicht parsbare url ist in v2 nicht darstellbar. Lesen liefert dann
                // weder host noch port; Writes, die sie berühren, scheitern am Fidelity-Check (422).
            }
        }
        JsonNode profile = d.remove("profile");
        if (present(profile)) {
            String mode = PROFILE_TO_MODE.get(profile.asText());
            if (mode == null) {
                throw new IllegalStateException("profile '" + profile.asText() + "' hat kein down-Mapping");
            }
            d.put("mode", mode);
        }
        return d;
    }

    private static boolean present(JsonNode node) {
        return node != null && !node.isNull() && !node.isMissingNode();
    }
}

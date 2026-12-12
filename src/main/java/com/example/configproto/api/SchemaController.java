package com.example.configproto.api;

import com.example.configproto.api.SchemaCatalog.Schema;
import com.example.configproto.engine.Json;
import com.example.configproto.engine.SchemaVersion;
import com.example.configproto.engine.VersionPolicy;
import com.example.configproto.schema.SchemaJson;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/schemas")
public class SchemaController {

    private final SchemaCatalog catalog;
    private final ConfigService service;

    public SchemaController(SchemaCatalog catalog, ConfigService service) {
        this.catalog = catalog;
        this.service = service;
    }

    @GetMapping
    public ArrayNode list() {
        ArrayNode out = Json.array();
        catalog.all().forEach(schema -> out.add(describe(schema)));
        return out;
    }

    @GetMapping("/{id}")
    public ResponseEntity<JsonNode> get(@PathVariable String id) {
        return catalog.find(id).map(schema -> ResponseEntity.ok().body((JsonNode) describe(schema)))
                .orElseGet(() -> notFound("Schema '" + id + "' gibt es nicht"));
    }

    private static ObjectNode describe(Schema schema) {
        ObjectNode out = Json.object().put("id", schema.id());
        ArrayNode versions = out.putArray("versions");
        for (SchemaVersion v : schema.registry().versions()) {
            VersionPolicy policy = schema.lifecycle().policy(v.number());
            ObjectNode entry = versions.addObject()
                    .put("version", v.number())
                    .put("status", policy.status().name())
                    .put("major", v.major())
                    .put("latest", v.number() == schema.registry().latestVersion());
            if (policy.deprecation() != null) {
                entry.put("deprecation", policy.deprecation().toString());
            }
            if (policy.sunset() != null) {
                entry.put("sunset", policy.sunset().toString());
            }
            ArrayNode fields = entry.putArray("fields");
            v.fields().forEach(f -> fields.add(f.name()));
        }
        return out;
    }

    /** Die Definition so, wie sie in der Datei steht bzw. hochgeladen wurde. */
    @GetMapping("/{id}/versions/{version}")
    public ResponseEntity<JsonNode> definition(@PathVariable String id, @PathVariable int version) {
        return catalog.find(id).flatMap(schema -> schema.definition(version))
                .map(d -> ResponseEntity.ok().body((JsonNode) d))
                .orElseGet(() -> notFound("Version v" + version + " von Schema '" + id + "' gibt es nicht"));
    }

    private static ResponseEntity<JsonNode> notFound(String message) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiExceptionHandler.body("not-found", message));
    }

    /** Bytes statt {@code JsonNode}, weil {@link SchemaJson#parse} strenger liest (z.B. keine doppelten Schlüssel). */
    @PostMapping
    public ResponseEntity<JsonNode> add(@RequestBody byte[] body) {
        ObjectNode definition = SchemaJson.parse(body);
        Schema schema = service.addSchema(definition);
        return ResponseEntity.created(URI.create(
                "/schemas/" + schema.id() + "/versions/" + schema.registry().latestVersion())).body(definition);
    }
}

package com.example.configproto.api;

import com.example.configproto.engine.SchemaRegistry;
import com.example.configproto.engine.SchemaVersion;
import com.example.configproto.engine.VersionLifecycle;
import com.example.configproto.engine.VersionPolicy;
import com.example.configproto.engine.VersionStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.stream.Collectors;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ConfigController {

    public static final String VERSION_HEADER = "Config-Schema-Version";
    public static final String MERGE_PATCH_JSON = "application/merge-patch+json";

    private final ConfigService service;
    private final SchemaRegistry registry;
    private final VersionLifecycle lifecycle;

    public ConfigController(ConfigService service, SchemaRegistry registry, VersionLifecycle lifecycle) {
        this.service = service;
        this.registry = registry;
        this.lifecycle = lifecycle;
    }

    @GetMapping("/configs/{id}")
    public ResponseEntity<JsonNode> get(@PathVariable String id,
                                        @RequestHeader(name = VERSION_HEADER, required = false) String version) {
        return respond(HttpStatus.OK, service.read(id, resolve(version)), null);
    }

    @PostMapping("/configs")
    public ResponseEntity<JsonNode> create(@RequestBody JsonNode body,
                                           @RequestHeader(name = VERSION_HEADER, required = false) String version) {
        ConfigService.Result result = service.create(body, resolve(version));
        return respond(HttpStatus.CREATED, result, URI.create("/configs/" + result.id()));
    }

    @PutMapping("/configs/{id}")
    public ResponseEntity<JsonNode> put(@PathVariable String id, @RequestBody JsonNode body,
                                        @RequestHeader(name = VERSION_HEADER, required = false) String version,
                                        @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        return respond(HttpStatus.OK, service.replace(id, body, resolve(version), ifMatch), null);
    }

    @PatchMapping(path = "/configs/{id}", consumes = {MERGE_PATCH_JSON, MediaType.APPLICATION_JSON_VALUE})
    public ResponseEntity<JsonNode> patch(@PathVariable String id, @RequestBody JsonNode patch,
                                          @RequestHeader(name = VERSION_HEADER, required = false) String version,
                                          @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        return respond(HttpStatus.OK, service.patch(id, patch, resolve(version), ifMatch), null);
    }

    @GetMapping("/schemas")
    public ArrayNode schemas() {
        ArrayNode out = JsonNodeFactory.instance.arrayNode();
        for (SchemaVersion v : registry.versions()) {
            VersionPolicy policy = lifecycle.policy(v.number());
            ObjectNode entry = out.addObject()
                    .put("version", v.number())
                    .put("status", policy.status().name())
                    .put("major", v.major())
                    .put("latest", v.number() == registry.latestVersion());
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

    private int resolve(String header) {
        if (header == null || header.isBlank()) {
            return registry.latestVersion();
        }
        try {
            return Integer.parseInt(header.trim());
        } catch (NumberFormatException e) {
            throw new BadRequestException(VERSION_HEADER + " muss eine Ganzzahl sein, war: " + header);
        }
    }

    private ResponseEntity<JsonNode> respond(HttpStatus status, ConfigService.Result result, URI location) {
        HttpHeaders headers = new HttpHeaders();
        headers.setETag("\"" + result.revision() + "\"");
        headers.set(VERSION_HEADER, String.valueOf(result.version()));
        if (location != null) {
            headers.setLocation(location);
        }
        if (result.noOp()) {
            headers.set("Config-Write", "no-op");
        }
        if (!result.resolvedConflicts().isEmpty()) {
            headers.set("Config-Conflicts-Resolved", result.policy() + ": " + result.resolvedConflicts().stream()
                    .map(c -> c.path().toString()).collect(Collectors.joining(", ")));
        }
        addLifecycleHeaders(headers, lifecycle.policy(result.version()));
        return new ResponseEntity<>(result.body(), headers, status);
    }

    /** {@code Deprecation} (RFC 9745) und {@code Sunset} (RFC 8594) für Versionen im Status DEPRECATED. */
    static void addLifecycleHeaders(HttpHeaders headers, VersionPolicy policy) {
        if (policy.status() != VersionStatus.DEPRECATED) {
            return;
        }
        headers.set("Deprecation", policy.deprecation() != null
                ? "@" + policy.deprecation().getEpochSecond() : "true");
        if (policy.sunset() != null) {
            headers.set("Sunset", DateTimeFormatter.RFC_1123_DATE_TIME.format(policy.sunset().atOffset(ZoneOffset.UTC)));
        }
    }
}

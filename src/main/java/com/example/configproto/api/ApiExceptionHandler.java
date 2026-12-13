package com.example.configproto.api;

import com.example.configproto.engine.Conflict;
import com.example.configproto.engine.ConflictException;
import com.example.configproto.engine.MigrationException;
import com.example.configproto.engine.SchemaDefinitionException;
import com.example.configproto.engine.UnknownVersionException;
import com.example.configproto.engine.UnprocessableException;
import com.example.configproto.engine.VersionGoneException;
import com.example.configproto.engine.Violation;
import com.example.configproto.store.ConfigNotFoundException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Fehler-Mapping: 409 Konflikt, 412 If-Match, 422 Validierung/Fidelity, 410 Version, 404, 400. */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(ConflictException.class)
    ResponseEntity<JsonNode> conflict(ConflictException e) {
        ObjectNode body = body("conflict", e.getMessage());
        ArrayNode conflicts = body.putArray("conflicts");
        for (Conflict c : e.conflicts()) {
            ObjectNode entry = conflicts.addObject();
            entry.put("path", c.path().toString());
            entry.set("from", valueOrNull(c.from()));
            entry.set("to", valueOrNull(c.to()));
            entry.set("stored", valueOrNull(c.stored()));
        }
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    @ExceptionHandler(UnprocessableException.class)
    ResponseEntity<JsonNode> unprocessable(UnprocessableException e) {
        ObjectNode body = body(e.kind().name().toLowerCase(), e.getMessage());
        ArrayNode violations = body.putArray("violations");
        for (Violation v : e.violations()) {
            violations.addObject().put("path", v.path()).put("message", v.message());
        }
        return ResponseEntity.unprocessableEntity().body(body);
    }

    @ExceptionHandler(MigrationException.class)
    ResponseEntity<JsonNode> migration(MigrationException e) {
        ObjectNode body = body("migration", "Umrechnung zwischen Schema-Versionen fehlgeschlagen: " + e.getMessage());
        body.putArray("violations").addObject()
                .put("path", e.violation().path()).put("message", e.violation().message());
        return ResponseEntity.unprocessableEntity().body(body);
    }

    @ExceptionHandler(SchemaDefinitionException.class)
    ResponseEntity<JsonNode> schemaDefinition(SchemaDefinitionException e) {
        ObjectNode body = body("schema-definition", "Ungültige Schema-Definition");
        ArrayNode errors = body.putArray("errors");
        e.errors().forEach(errors::add);
        return ResponseEntity.unprocessableEntity().body(body);
    }

    @ExceptionHandler(SchemaExistsException.class)
    ResponseEntity<JsonNode> schemaExists(SchemaExistsException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body("schema-exists", e.getMessage()));
    }

    @ExceptionHandler(VersionGoneException.class)
    ResponseEntity<JsonNode> gone(VersionGoneException e) {
        ObjectNode body = body("version-gone", e.getMessage())
                .put("version", e.version())
                .put("versionStatus", e.status().name());
        return ResponseEntity.status(HttpStatus.GONE).body(body);
    }

    @ExceptionHandler(UnknownVersionException.class)
    ResponseEntity<JsonNode> unknownVersion(UnknownVersionException e) {
        HttpStatus status = e.tooNew() ? HttpStatus.BAD_REQUEST : HttpStatus.GONE;
        return ResponseEntity.status(status).body(body("unknown-version", e.getMessage()).put("version", e.version()));
    }

    @ExceptionHandler(ConfigNotFoundException.class)
    ResponseEntity<JsonNode> notFound(ConfigNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body("not-found", e.getMessage()));
    }

    @ExceptionHandler(PreconditionFailedException.class)
    ResponseEntity<JsonNode> preconditionFailed(PreconditionFailedException e) {
        return ResponseEntity.status(HttpStatus.PRECONDITION_FAILED).body(body("precondition-failed", e.getMessage()));
    }

    @ExceptionHandler(BadRequestException.class)
    ResponseEntity<JsonNode> badRequest(BadRequestException e) {
        return ResponseEntity.badRequest().body(body("bad-request", e.getMessage()));
    }

    /** Sonst antwortet Spring selbst, ohne {@code error} und ohne {@link LifecycleHeaders}. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<JsonNode> unreadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest().body(body("bad-request", "Body fehlt oder ist kein gültiges JSON"));
    }

    static ObjectNode body(String error, String message) {
        return JsonNodeFactory.instance.objectNode().put("error", error).put("message", message);
    }

    private static JsonNode valueOrNull(JsonNode node) {
        return node == null || node.isMissingNode() ? NullNode.getInstance() : node;
    }
}

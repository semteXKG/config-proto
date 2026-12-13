package com.example.configproto.api;

import com.example.configproto.api.SchemaCatalog.Schema;
import com.example.configproto.engine.SchemaRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * Ergänzt Fehler aus {@link ApiExceptionHandler} um die {@link LifecycleHeaders}, soweit sich Schema und Version aus der
 * Anfrage ergeben. Antworten mit 410 oder unbekannter Version nennen außerdem, welche stattdessen gehen.
 */
@ControllerAdvice
class ErrorLifecycleAdvice implements ResponseBodyAdvice<JsonNode> {

    private static final Set<String> VERSION_ERRORS = Set.of("version-gone", "unknown-version");

    private final ConfigService service;

    ErrorLifecycleAdvice(ConfigService service) {
        this.service = service;
    }

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return returnType.getContainingClass() == ApiExceptionHandler.class;
    }

    @Override
    public JsonNode beforeBodyWrite(JsonNode body, MethodParameter returnType, MediaType contentType,
                                    Class<? extends HttpMessageConverter<?>> converterType, ServerHttpRequest request,
                                    ServerHttpResponse response) {
        if (!(request instanceof ServletServerHttpRequest servlet)) {
            return body;
        }
        Optional<Schema> found = schemaOf(servlet.getServletRequest());
        if (found.isEmpty()) {
            return body;
        }
        Schema schema = found.get();
        SchemaRegistry registry = schema.registry();
        LifecycleHeaders.addSchema(response.getHeaders(), schema.id(), registry.latestVersion());
        versionOf(servlet.getServletRequest(), registry).ifPresent(version -> LifecycleHeaders.addVersion(
                response.getHeaders(), schema.id(), version, schema.lifecycle().policy(version)));

        if (body instanceof ObjectNode error && VERSION_ERRORS.contains(error.path("error").asText())) {
            error.put("latestVersion", registry.latestVersion());
            ArrayNode supported = error.putArray("supportedVersions");
            schema.lifecycle().supportedVersions().forEach(supported::add);
        }
        return body;
    }

    /** Schema der angesprochenen Config, beim Anlegen das aus dem Header; leer für andere Pfade. */
    private Optional<Schema> schemaOf(HttpServletRequest request) {
        if (!(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String pattern)) {
            return Optional.empty();
        }
        return switch (pattern) {
            case "/configs" -> service.findSchema(request.getHeader(ConfigController.SCHEMA_HEADER));
            case "/configs/{id}" -> request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE)
                    instanceof Map<?, ?> path ? service.findSchemaOf(String.valueOf(path.get("id"))) : Optional.empty();
            default -> Optional.empty();
        };
    }

    /** Version, für die sich der Client ausgibt; leer, wenn es sie nicht gibt. */
    private static Optional<Integer> versionOf(HttpServletRequest request, SchemaRegistry registry) {
        String header = request.getHeader(ConfigController.VERSION_HEADER);
        if (header == null || header.isBlank()) {
            return Optional.of(registry.latestVersion());
        }
        return registry.versions().stream().map(v -> v.number())
                .filter(number -> String.valueOf(number).equals(header.trim())).findFirst();
    }
}

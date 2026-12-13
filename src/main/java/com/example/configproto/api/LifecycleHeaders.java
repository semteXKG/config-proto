package com.example.configproto.api;

import com.example.configproto.engine.VersionPolicy;
import com.example.configproto.engine.VersionStatus;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.springframework.http.HttpHeaders;

/**
 * Was jede Antwort auf {@code /configs} über Schema und Version mitteilt, auch Fehler. Ab DEPRECATED kommen
 * {@code Deprecation} (RFC 9745), {@code Sunset} (RFC 8594) und ein Link auf die Übersicht der Versionen dazu.
 */
final class LifecycleHeaders {

    static final String STATUS = "Config-Schema-Status";
    static final String LATEST = "Config-Schema-Latest";
    /** Für das Ende des Schreibens gibt es keinen Standard-Header, {@code Sunset} nennt nur das endgültige Ende. */
    static final String READ_ONLY_FROM = "Config-Schema-Read-Only-From";

    /** HTTP-Datum nach RFC 9110, immer mit zweistelligem Tag. {@code RFC_1123_DATE_TIME} lässt die Null weg. */
    private static final DateTimeFormatter HTTP_DATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);

    private LifecycleHeaders() {
    }

    static void addSchema(HttpHeaders headers, String schema, int latest) {
        headers.set(ConfigController.SCHEMA_HEADER, schema);
        headers.set(LATEST, String.valueOf(latest));
    }

    static void addVersion(HttpHeaders headers, String schema, int version, VersionPolicy policy) {
        headers.set(ConfigController.VERSION_HEADER, String.valueOf(version));
        headers.set(STATUS, policy.status().name());
        if (policy.status() == VersionStatus.SUPPORTED) {
            return;
        }
        if (policy.deprecation() != null) {
            headers.set("Deprecation", "@" + policy.deprecation().getEpochSecond());
        }
        if (policy.readOnlyFrom() != null) {
            headers.set(READ_ONLY_FROM, policy.readOnlyFrom().toString());
        }
        if (policy.sunset() != null) {
            headers.set("Sunset", httpDate(policy.sunset()));
        }
        headers.set(HttpHeaders.LINK, "</schemas/" + schema + ">; rel=\"deprecation\"; type=\"application/json\"");
    }

    private static String httpDate(Instant instant) {
        return HTTP_DATE.format(instant);
    }
}

package io.lumnik.hub.process;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.json.Mappers;
import io.lumnik.hub.audit.AuditRecorder;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * What a Process on rows observes (#2287), stored structured so it can be read back: on an Entity view, the match
 * values in the Entity's {@code match} order ({@code {"match": [...]}}), what {@link FusedRowReader} reads a fused row
 * by; on a table, the row's {@code id} ({@code {"id": "..."}}, as text: a bigserial can exceed 2^53). {@code json} is
 * compact JSON; {@code digest} its SHA-256 in lowercase hex, the subject row's key, bounded whatever it holds.
 */
public record RowSubject(String json, String digest) {

    private static final ObjectMapper JSON = Mappers.canonical().build();
    private static final String MATCH = "match";
    private static final String ID = "id";

    public static RowSubject ofMatch(List<String> values) {
        if (values.isEmpty() || values.stream().anyMatch(Objects::isNull)) throw new IllegalArgumentException("a fused row's subject is every match value");
        ObjectNode subject = JSON.createObjectNode();
        ArrayNode match = subject.putArray(MATCH);
        values.forEach(match::add);
        return of(subject);
    }

    public static RowSubject ofRow(long id) {
        ObjectNode subject = JSON.createObjectNode();
        subject.put(ID, Long.toString(id));
        return of(subject);
    }

    /** A subject as {@code core.process_row_subject.subject} keeps it. */
    public static RowSubject parse(String stored) {
        try {
            return of(JSON.readTree(stored));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("a stored subject is not JSON", e);
        }
    }

    /** The fused row's key, on an Entity view. */
    Optional<FusedRowReader.FusedKey> fusedKey() {
        JsonNode match = tree().get(MATCH);
        if (match == null) return Optional.empty();
        List<String> values = new ArrayList<>();
        match.forEach(v -> values.add(v.asText()));
        return Optional.of(new FusedRowReader.FusedKey(values));
    }

    /** The row's id, on a table. */
    public OptionalLong rowId() {
        JsonNode id = tree().get(ID);
        return id == null ? OptionalLong.empty() : OptionalLong.of(Long.parseLong(id.asText()));
    }

    private JsonNode tree() {
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a subject is JSON", e);   // never: json is written by of()
        }
    }

    private static RowSubject of(JsonNode subject) {
        String json;
        try {
            json = JSON.writeValueAsString(subject);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a subject could not be written", e);   // never for a tree
        }
        return new RowSubject(json, AuditRecorder.sha256(json));
    }
}

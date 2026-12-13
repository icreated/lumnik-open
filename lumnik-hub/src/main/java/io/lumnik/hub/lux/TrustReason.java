package io.lumnik.hub.lux;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One reason a stream is trusted or not: a code, never a sentence. {@code path} runs from the metric down to
 * {@code component}. {@code writer} is the connector of the stream {@code component} names, as the reader found it; null
 * for a reason on a result, an entity or a table. Never said: what a caller may know of the stream is judged by it, never
 * by the component cut at a {@code /}, which a connector's name and an endpoint's may hold.
 */
public record TrustReason(String code, TrustState state, String component, UUID writer, Instant since, String zone,
        Instant judgedAt, List<String> path) {

    /** A reason on a result or what it reads, the last node of {@code path}: no writer, no instant, no zone. */
    static TrustReason on(String code, TrustState state, List<String> path) {
        return new TrustReason(code, state, path.get(path.size() - 1), null, null, null, null, path);
    }
}

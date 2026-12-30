package io.lumnik.hub.lux;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One reason a stream is trusted or not: a code, never a sentence. {@code path} runs from the metric down to
 * {@code component}. {@code writer} is the connector of the stream {@code component} names, as the reader found it; null
 * for a reason on a result, an entity or a table. Never said: what a caller may know of the stream is judged by it, never
 * by the component cut at a {@code /}, which a connector's name and an endpoint's may hold. {@code column} and
 * {@code count} say how many rows the Entity left out and, for a value, of which column (#2720); null otherwise.
 * {@code holds} and {@code held} are the dates of the older export a source of one file holds and of the newest it held
 * before (#2840); null otherwise.
 */
public record TrustReason(String code, TrustState state, String component, UUID writer, Instant since, String zone,
        Instant judgedAt, List<String> path, String column, Long count, Instant holds, Instant held) {

    /** A reason that counts nothing. */
    public TrustReason(String code, TrustState state, String component, UUID writer, Instant since, String zone,
                       Instant judgedAt, List<String> path) {
        this(code, state, component, writer, since, zone, judgedAt, path, null, null, null, null);
    }

    /** An export older than one read before was put back at the end of {@code path} (#2840): told, never a doubt. */
    static TrustReason steppedBack(UUID writer, List<String> path, Instant holds, Instant held) {
        return new TrustReason(ReasonCodes.DELIVERY_STEPPED_BACK, TrustState.ATTESTED, path.getLast(), writer, null, null,
            null, path, null, null, holds, held);
    }

    /** What the Entity left out of a result (#2720): {@code count} rows, for want of a value of {@code column} or of a key. */
    static TrustReason leftOut(String code, TrustState state, List<String> path, String column, long count) {
        return new TrustReason(code, state, path.getLast(), null, null, null, null, path, column, count, null, null);
    }

    /** A reason on a result or what it reads, the last node of {@code path}: no writer, no instant, no zone. */
    static TrustReason on(String code, TrustState state, List<String> path) {
        return new TrustReason(code, state, path.get(path.size() - 1), null, null, null, null, path);
    }
}

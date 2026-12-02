package io.lumnik.hub.metric;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A materialised metric's state for one tenant (#2156). {@link State#COMPUTING} or not is decided in the reader's own
 * snapshot, from {@code core.metric_generation}: a current generation at the view's version, or none
 * ({@link MetricReader#inSnapshot}). {@link State#REFRESHING}, {@code since} and {@code lastError} come from
 * {@code core.metric_refresh} after that snapshot's commit ({@link MetricRefreshStore#advise}): they inform, they never
 * change what is served. {@code asOf} and {@code computedAt} are the generation's, null while computing ({@code asOf}
 * also when no source landed); {@code coverageAsOf} is the coverage an {@code over_time} generation was cut at (#2248),
 * null for any other or when none was known; {@code since} is the pending obligation's {@code requested_at}, null when none is.
 */
public record Availability(State state, Instant asOf, Instant computedAt, Instant since, String lastError,
                           Instant coverageAsOf) {

    public enum State { CURRENT, REFRESHING, COMPUTING }

    static Availability current(Instant asOf, Instant computedAt, Instant coverageAsOf) {
        return new Availability(State.CURRENT, asOf, computedAt, null, null, coverageAsOf);
    }

    /** No current generation at the version read: {@link State#COMPUTING}, with no date. */
    static final Availability NO_GENERATION = new Availability(State.COMPUTING, null, null, null, null, null);

    /** No current generation: nothing may be served, whatever the view returns. */
    public boolean computing() {
        return state == State.COMPUTING;
    }

    /**
     * What the door says of it: {@code state} in lower case, then each of {@code computedAt}, {@code since},
     * {@code lastError}, {@code coverageAsOf} that holds a value.
     */
    public Map<String, Object> said() {
        Map<String, Object> said = new LinkedHashMap<>();
        said.put("state", state.name().toLowerCase(Locale.ROOT));
        if (computedAt != null) said.put("computedAt", computedAt.toString());
        if (since != null) said.put("since", since.toString());
        if (lastError != null) said.put("lastError", lastError);
        if (coverageAsOf != null) said.put("coverageAsOf", coverageAsOf.toString());
        return said;
    }
}

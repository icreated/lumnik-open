package io.lumnik.hub.metric;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A materialised metric's state for one tenant (#2156). {@link State#COMPUTING} or not is decided in the reader's own
 * snapshot, from {@code core.metric_generation}: a current generation at the view's version, or none
 * ({@link MetricReader#inSnapshot}). {@link State#REFRESHING}, {@code since} and {@code lastError} come from
 * {@code core.metric_refresh} after that snapshot's commit ({@link MetricRefreshStore#advise}): they inform, they never
 * change what is served. {@code asOf} and {@code computedAt} are the generation's, null while computing ({@code asOf}
 * also when a source attests nothing, #2343); {@code coverageAsOf} is the coverage an {@code over_time} or
 * {@code periods} generation was cut at (#2248, #2304), null for any other or when none was known; {@code since} is the
 * pending obligation's {@code requested_at}, null when none is. {@code windows} (#2319) is the stored text of the
 * windows a {@code periods} generation was cut at, by entry, read with its dates: the Ask parses it only to cite one of
 * them ({@link StoredCitation#cited}). Null for any other generation, and for one built before they were kept.
 * {@code heldBy} (#2400) is the source holding {@code asOf}, as the generation stored it; null with it, and for a
 * generation from before. {@code generation} (#2336) is the id of the {@code core.metric_generation} row the rows were
 * read from, null when none: internal, never said by a door ({@link #said}). {@code leftOut} (#2720) is what the Entity
 * left out of the result, null for one computed before that was counted; its tables are named by the door
 * ({@link HeldByNames#shown(long, List)}).
 */
public record Availability(State state, Instant asOf, Instant computedAt, Instant since, String lastError,
                           Instant coverageAsOf, String windows, HeldBy heldBy,
                           Long generation, List<LeftOut> leftOut) {

    /** A state that says nothing of what the result leaves out (#2720). */
    public Availability(State state, Instant asOf, Instant computedAt, Instant since, String lastError,
                        Instant coverageAsOf, String windows, HeldBy heldBy, Long generation) {
        this(state, asOf, computedAt, since, lastError, coverageAsOf, windows, heldBy, generation, null);
    }

    /** This one, with what its result leaves out: null when it was computed before that was counted. */
    Availability leavingOut(List<LeftOut> leftOut) {
        return new Availability(state, asOf, computedAt, since, lastError, coverageAsOf, windows, heldBy, generation, leftOut);
    }

    public enum State { CURRENT, REFRESHING, COMPUTING }

    static Availability current(Instant asOf, Instant computedAt, Instant coverageAsOf) {
        return current(asOf, computedAt, coverageAsOf, null);
    }

    static Availability current(Instant asOf, Instant computedAt, Instant coverageAsOf, String windows) {
        return current(asOf, computedAt, coverageAsOf, windows, null);
    }

    static Availability current(Instant asOf, Instant computedAt, Instant coverageAsOf, String windows, HeldBy heldBy) {
        return current(asOf, computedAt, coverageAsOf, windows, heldBy, null);
    }

    static Availability current(Instant asOf, Instant computedAt, Instant coverageAsOf, String windows, HeldBy heldBy,
                                Long generation) {
        return new Availability(State.CURRENT, asOf, computedAt, null, null, coverageAsOf, windows, heldBy, generation);
    }

    /** No current generation at the version read: {@link State#COMPUTING}, with no date. */
    static final Availability NO_GENERATION = new Availability(State.COMPUTING, null, null, null, null, null, null,
        null, null);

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

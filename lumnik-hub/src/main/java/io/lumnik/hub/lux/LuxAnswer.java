package io.lumnik.hub.lux;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lux's answer (#2336), the contract {@code lux/lux-v1.schema.json} describes: per vital, the business verdict and the
 * trust verdict side by side, never flattened, and {@code confirmed}, whether trust confirms the business answer.
 * Codes, never sentences; times are UTC instants; no business value. A reader accepts fields and codes it does not
 * know; removing or renaming one is {@code "lux": "2"}.
 */
public record LuxAnswer(String lux, Instant observedAt, List<RuleVerdict> rules, Summary summary) {

    /** The contract's version on the wire. */
    public static final String VERSION = "1";

    public LuxAnswer(Instant observedAt, List<RuleVerdict> rules) {
        this(VERSION, observedAt, rules, Summary.of(rules));
    }

    /** One vital: {@code id} is {@code vital:<name>}, {@code metric} {@code metric:<name>}. */
    public record RuleVerdict(String id, String metric, Business business, Trust trust, boolean confirmed) {}

    /** What the rule concludes, and why; {@code evaluatedOn} names the result it judged, absent when it read none. */
    public record Business(String state, String reason, Policy policy,
                           @JsonInclude(Include.NON_NULL) EvaluatedOn evaluatedOn) {}

    /** The rule as declared: its name, the revision of its last apply, and the role that owns its thresholds. */
    public record Policy(String name, long revision, Instant appliedAt, @JsonInclude(Include.NON_NULL) String owner) {}

    /** The result the verdict judged: its generation, the definition it was computed from, and when. */
    public record EvaluatedOn(Long generation, Integer definitionVersion, Instant computedAt) {}

    /**
     * How far the result can be trusted: the worst reason's state, what its sources attest (null when nothing does), the
     * reasons that are not « attested », at most {@link AttestationPaths#MAX_REASONS}, and how many more were left out.
     * {@code accepted} (#2720) is what the Entity left out of the result and its source accepts, absent when nothing: it
     * lowers nothing, so it is never among the reasons.
     */
    public record Trust(String state, Instant attestedUntil, List<Reason> reasons, int omitted,
                        @JsonInclude(Include.NON_EMPTY) List<Reason> accepted) {}

    /** One trust reason as the caller may be told it: {@code component} absent when it may not know that node. */
    public record Reason(String code, @JsonInclude(Include.NON_NULL) String component,
                         @JsonInclude(Include.NON_NULL) Instant since, @JsonInclude(Include.NON_NULL) String zone,
                         @JsonInclude(Include.NON_NULL) Instant judgedAt, List<String> path,
                         @JsonInclude(Include.NON_NULL) String column, @JsonInclude(Include.NON_NULL) Long count,
                         @JsonInclude(Include.NON_NULL) Instant holds, @JsonInclude(Include.NON_NULL) Instant held) {

        /** {@code r} on the wire, already narrowed to what the caller may know ({@link LuxVisibility}). */
        static Reason of(TrustReason r) {
            return new Reason(r.code(), r.component(), r.since(), r.zone(), r.judgedAt(), r.path(), r.column(), r.count(),
                r.holds(), r.held());
        }
    }

    /** How many rules stand in each state of each floor; every state is present, zero included. */
    public record Summary(Map<String, Integer> business, Map<String, Integer> trust) {

        static Summary of(List<RuleVerdict> rules) {
            Map<String, Integer> business = new LinkedHashMap<>();
            for (BusinessState s : BusinessState.values()) business.put(s.wire(), 0);
            Map<String, Integer> trust = new LinkedHashMap<>();
            for (TrustState s : TrustState.values()) trust.put(s.wire(), 0);
            for (RuleVerdict r : rules) {
                business.merge(r.business().state(), 1, Integer::sum);
                trust.merge(r.trust().state(), 1, Integer::sum);
            }
            return new Summary(business, trust);
        }
    }
}

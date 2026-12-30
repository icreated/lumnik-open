package io.lumnik.hub.lux;

/** The reason codes of a Lux answer (#2336), business and trust, each spelled once: the contract's words. */
final class ReasonCodes {

    // the business floor
    static final String RULE_HEALTHY = "rule.healthy";
    static final String RULE_WATCH = "rule.watch";
    static final String RULE_CRITICAL = "rule.critical";
    static final String VALUE_UNKNOWN = "value.unknown";
    static final String RESULT_NONE = "result.none";
    static final String POLICY_INVALID = "policy.invalid";
    /** Both floors: a read that failed. */
    static final String EVALUATION_ERROR = "evaluation.error";

    // the trust floor
    static final String DELIVERY_HEALTHY = "delivery.healthy";
    static final String DELIVERY_MISSED = "delivery.missed";
    static final String DELIVERY_UNCHECKED = "delivery.unchecked";
    static final String DELIVERY_SUSPENDED = "delivery.suspended";
    /** #2840: an export older than one read before was put back. It lowers nothing: the figure and its date are its. */
    static final String DELIVERY_STEPPED_BACK = "delivery.stepped-back";
    static final String EXPECTATION_NONE = "expectation.none";
    static final String RUN_FAILED = "run.failed";
    static final String RUN_PARTIAL = "run.partial";
    static final String RUN_CANCELLED = "run.cancelled";
    static final String CONTENT_ROWS_LOST = "content.rows-lost";
    static final String CONTENT_ENCODING_UNPROVEN = "content.encoding-unproven";
    static final String CONTENT_CELLS_LOST = "content.cells-lost";
    static final String CONTENT_KEYS_MISSING = "content.rows-without-key";
    static final String CONTENT_UNITS_UNKNOWN = "content.units-unknown";
    static final String ATTESTATION_NONE = "attestation.none";
    static final String ATTESTATION_DEPTH = "attestation.depth";
    static final String RESULT_BEHIND = "result.behind";
    static final String RESULT_UNPROVEN = "result.unproven";
    static final String COMPUTATION_FAILED = "metric.computation-failed";

    private ReasonCodes() {}
}

package io.lumnik.hub.metric;

/** How one build of a materialised metric ended (#2156): what {@link MetricRefreshStore#ended} does with its obligation. */
public enum MaterializeOutcome {
    /** The generation was published: the obligation is done unless a newer request replaced it. */
    PUBLISHED,
    /** A newer request or generation made this build moot: nothing published, the obligation is done as for a publish. */
    SUPERSEDED,
    /** A DDL on the metric's sources preempted the build: try again soon, without counting a failure. */
    DDL_PREEMPTED,
    /** The build ran past its time budget: a failure, retried with a back-off. */
    TIMEOUT,
    /** The build failed: a failure, retried with a back-off. */
    ERROR,
    /** Another worker holds this build: nothing was done, and the obligation stays as it is. */
    SKIPPED;

    /** The {@code last_error} of an ending that brings no detail: a timeout's is its own name, the others' none. */
    String errorWithoutDetail() {
        return this == TIMEOUT ? "timeout" : null;
    }
}

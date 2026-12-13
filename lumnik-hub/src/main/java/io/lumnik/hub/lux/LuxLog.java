package io.lumnik.hub.lux;

import org.jboss.logging.Logger;

/** How Lux logs a read that failed (#2336), on its caller's logger. */
final class LuxLog {

    private LuxLog() {}

    /**
     * An {@code evaluation.error} in the log: its code, its component and the failure's class and message at WARN —
     * once per read, a monitoring check polling every minute — its stack at DEBUG.
     */
    static void failure(Logger log, String component, String what, Exception e) {
        log.warnf("lux: %s on %s: %s (%s: %s)", ReasonCodes.EVALUATION_ERROR, component, what,
            e.getClass().getSimpleName(), e.getMessage());
        log.debugf(e, "lux: %s on %s: %s", ReasonCodes.EVALUATION_ERROR, component, what);
    }
}

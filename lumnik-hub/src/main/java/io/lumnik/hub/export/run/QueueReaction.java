package io.lumnik.hub.export.run;

import io.lumnik.common.error.Throwables;
import io.lumnik.hub.export.destination.FileDestinationException;

/**
 * What a failed entry run does to its Export's queue (#2234): spec 2026-11-30 §10's table as code. The document's
 * failure lets the queue go on; a destination that cannot be reached pauses it; one that refuses its configuration
 * suspends it. The destination says which ({@link FileDestinationException#fault()}); a failure of the publication
 * no destination classified counts as unreachable — the queue retries, capped at 1 h, rather than stopping.
 */
public enum QueueReaction {
    GO_ON, PAUSE, SUSPEND;

    public static QueueReaction after(ExportFailureCode code, Throwable failure) {
        for (Throwable t : Throwables.causeChain(failure)) {
            // #2288: a joined metric not computed yet is a wait: the queue tries again
            if (t instanceof ExportRunFailure.JoinedMetricNotComputed) return PAUSE;
            if (t instanceof FileDestinationException d) {
                return switch (d.fault()) {
                    case DOCUMENT -> GO_ON;
                    case UNREACHABLE -> PAUSE;
                    case REFUSED -> SUSPEND;
                };
            }
        }
        return code == ExportFailureCode.PUBLICATION ? PAUSE : GO_ON;
    }
}

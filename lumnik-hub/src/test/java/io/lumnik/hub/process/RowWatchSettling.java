package io.lumnik.hub.process;

/**
 * What a test outside this package needs to bring row Processes on an Entity joining a metric to rest (#2302's
 * capture IT): the reverse index a join's re-evaluation reads, and the baselines and fan-out a publication starts.
 */
public final class RowWatchSettling {

    private RowWatchSettling() {}

    /** The reverse match index of the Entity behind {@code view}, as a publication's fan-out reads it. */
    public static void ensureReverse(MatchIndexes indexes, String view) {
        indexes.ensureReverse(indexes.reverse(indexes.storedEntityHubwide(view).orElseThrow()));
    }

    /** Every baseline started, the fan-out queued drained, and the baselines a parked page started. */
    public static void settle(RowBaseline baseline, LookupFanOut fanOut) {
        baseline.runAll();
        fanOut.drain(500);
        baseline.runAll();
    }
}

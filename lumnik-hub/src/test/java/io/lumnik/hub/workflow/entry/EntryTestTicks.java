package io.lumnik.hub.workflow.entry;

/**
 * The entries' two loops, ticked by hand from a test of another package (#2233: an Export on an entry, end to end).
 * Their {@code @Scheduled} methods stay package-private; the cadences are off in {@code %test}.
 */
public final class EntryTestTicks {

    private EntryTestTicks() {}

    /** One sweep of the epochs: what turns a new entry {@code OBSERVING}. */
    public static void sweep(EntryBaseline baseline) {
        baseline.sweep();
    }

    /** One tick of the consumer of the carried versions: what writes {@code workflow.entered}. */
    public static void tick(WorkflowEntryConsumer consumer) {
        consumer.tick();
    }
}

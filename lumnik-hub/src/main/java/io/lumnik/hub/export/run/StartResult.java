package io.lumnik.hub.export.run;

import java.util.UUID;

/** What {@link ExportRunner#start} answered. Only {@link Started} means a run now exists. */
public sealed interface StartResult {

    /** A row was claimed: {@code Running} with its worker submitted, or — with the run queue on — {@code Queued} for the dispatcher. */
    record Started(UUID runId) implements StartResult {}

    /** Another run of this export holds the lock or the in-flight slot. {@code runId} is that
     *  run when the ledger could name it, and null when only the lock answered (no row yet). */
    record AlreadyRunning(UUID runId) implements StartResult {}

    /** This occurrence was already claimed at this attempt, or already delivered. */
    record OccurrenceTaken() implements StartResult {}

    /** No export of that name in this tenant. */
    record NotFound() implements StartResult {}

    /**
     * The export was removed and applied again since the caller read it (#2394): another Export now holds the name.
     * Nothing was claimed; the gesture is to start it again. To the scheduler, also: its schedule has no such slot any
     * more (#2868), or its tenant was paused (#2869).
     */
    record Changed() implements StartResult {}

    /** #2485: a unit moved under the export, {@code cause} says which; it runs again once applied again. */
    record Suspended(String cause) implements StartResult {}
}

package io.lumnik.hub.export.run;

import java.time.Instant;
import java.util.UUID;

/**
 * One request to run an export — what a manual trigger and a due cron slot both build before
 * calling the same {@link ExportRunner#start}. {@code cause} says why the run exists and carries
 * what that trigger needs (a cron slot); {@code actorId} says who asked, null for the scheduler.
 * A null {@code artifactTime} means "now", which is what a manual run resolves its filename tokens
 * against. A retry carries its original's cause and artifact time, so it publishes under the same
 * name.
 */
public record ExportRunRequest(long tenantId, String exportName, RunCause cause, Long actorId,
                               Instant artifactTime, int attempt, UUID retryOf) {

    /** The shape before {@link RunCause} (#2233): {@code occurrence} non-null iff the trigger is a schedule. */
    public ExportRunRequest(long tenantId, String exportName, ExportTrigger trigger, Long actorId,
                            Instant occurrence, Instant artifactTime, int attempt, UUID retryOf) {
        this(tenantId, exportName, RunCause.of(trigger, occurrence), actorId, artifactTime, attempt, retryOf);
    }

    /** A first manual attempt, resolved against the moment it was asked for. */
    public static ExportRunRequest manual(long tenantId, String exportName, Long actorId) {
        return new ExportRunRequest(tenantId, exportName, new RunCause.Manual(), actorId, null, 1, null);
    }

    public ExportTrigger trigger() {
        return cause.trigger();
    }

    /** The cron slot of a scheduled run; null for any other cause. */
    public Instant occurrence() {
        return RunCause.occurrenceOf(cause);
    }
}

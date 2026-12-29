package io.lumnik.hub.connector.delivery;

import java.time.Instant;
import java.util.function.Supplier;

/**
 * One endpoint's expected delivery, as persisted (#2274).
 *
 * @param baselineAt   no deadline at or before it is ever judged
 * @param lastJudged   the last deadline judged
 * @param replayedTo   the last run replayed, null before the first
 * @param consumedAt   the newest coverage credited, to a deadline or to ending a streak
 * @param streakSince  the first missed deadline of the open streak; a {@code SUSPENDED} observation keeps the streak it
 *                     found open, for the resume to give back (#2574). On a baseline nothing was judged since, the miss
 *                     another expectation had judged, whose file is still missing (#2718): not a streak ({@link
 *                     #holdsStreak})
 * @param streakFloor  that deadline's floor: a coverage must be above it to end the streak. Without a streak, what a
 *                     coverage must be above to meet a baseline nothing was judged since ({@link #uncheckedSince})
 * @param decisionKey  the durable key of the decision the open streak published, null when none is open
 */
record Observation(DeliveryState state, String reason, String fingerprint, Instant baselineAt,
                          Instant lastJudged, RunRef replayedTo, Instant consumedAt, Instant streakSince,
                          Instant streakFloor, String decisionKey) {

    /** What an endpoint never observed holds: nothing. */
    static final Observation NONE = new Observation(null, null, null, null, null, null, null, null, null, null);

    Observation healthy(Instant consumed) {
        return new Observation(DeliveryState.HEALTHY, null, fingerprint, baselineAt, lastJudged, replayedTo, consumed,
            null, null, null);
    }

    Observation missedSince(Instant deadline, Instant floor) {
        return new Observation(DeliveryState.MISSED, null, fingerprint, baselineAt, lastJudged, replayedTo, consumedAt,
            deadline, floor, null);
    }

    Observation judged(Instant deadline) {
        return new Observation(state, reason, fingerprint, baselineAt, deadline, replayedTo, consumedAt, streakSince,
            streakFloor, decisionKey);
    }

    Observation replayed(RunRef run) {
        return new Observation(state, reason, fingerprint, baselineAt, lastJudged, run, consumedAt, streakSince,
            streakFloor, decisionKey);
    }

    /** The same observation suspended for {@code why}: nothing is judged while it is, its open streak is kept. */
    Observation suspended(String why) {
        return new Observation(DeliveryState.SUSPENDED, why, fingerprint, baselineAt, lastJudged, replayedTo, consumedAt,
            streakSince, streakFloor, decisionKey);
    }

    /**
     * The kept streak given back at a new epoch (#2574): a baseline at {@code at}, the deadlines up to {@code judged}
     * never judged, and the runs since the last replayed still to replay — a late file read meanwhile ends the streak.
     */
    Observation resumed(Instant at, Instant judged) {
        return new Observation(DeliveryState.MISSED, null, fingerprint, at, judged, replayedTo, consumedAt, streakSince,
            streakFloor, decisionKey);
    }

    /**
     * Since when this observation reads {@link SourceDelivery#UNCHECKED}, null when it does not: the one rule a
     * decision's sources, {@code lm connector get} and Lux say it by. Only a {@code HEALTHY} one may, for one of two
     * deadlines:
     * <ul>
     *   <li>the first one passed at {@code now} that no completed run has judged (#2284 review, #2359): a deadline is
     *       judged by the first Completed run that starts after it; one still open, failed or cancelled judges
     *       nothing, a Partial one credits only the files it read (#2374);</li>
     *   <li>the last one before the baseline, when nothing was judged since and {@code lastFile}, the newest file read,
     *       does not meet it (#2718): a baseline delivers nothing by itself. {@code lastFile} is asked for this one
     *       only.</li>
     * </ul>
     */
    Instant uncheckedSince(Expects e, Instant now, Supplier<Instant> lastFile) {
        if (state != DeliveryState.HEALTHY) return null;
        Instant judged = lastJudged != null ? lastJudged : baselineAt;
        if (judged == null) return null;
        Instant passed = now == null ? null : e.lastDeadlineAtOrBefore(now);
        if (passed != null && passed.isAfter(judged)) return e.firstDeadlineAfter(judged);
        if (lastJudged == null || baselineAt == null || lastJudged.isAfter(baselineAt)) return null;
        if (meetsBaseline(e, lastFile.get())) return null;
        return streakSince != null ? streakSince : lastJudged;
    }

    /** Whether {@code file} is newer than what this observation's last deadline, or the miss it carries, asks for. */
    boolean meetsBaseline(Expects e, Instant file) {
        return file != null && file.isAfter(DeliveryReplay.latest(e.previousDeadline(lastJudged), streakFloor));
    }

    /**
     * This baseline once {@code file} was read (#2718). A file that brings what it still misses is credited, by whoever
     * sees it first, the reconcile that takes the baseline or the replay: so it never meets the next deadline too. One
     * written the day of the next deadline is that deadline's, and is left for it: a deadline moved later the same day
     * is still ahead. Unchanged when the baseline misses nothing.
     */
    Observation credited(Expects e, Instant file) {
        if (state != DeliveryState.HEALTHY || streakFloor == null || !meetsBaseline(e, file)) return this;
        return e.dayOf(file).equals(e.dayOf(e.firstDeadlineAfter(lastJudged))) ? this : healthy(file);
    }

    /** Whether it holds a streak judged under {@code expected}: open, or kept by a pause; not a miss carried. */
    boolean holdsStreak(String expected) {
        boolean kept = state == DeliveryState.SUSPENDED && baselineAt != null;   // a pause keeps a streak's baseline only
        return streakSince != null && (state == DeliveryState.MISSED || kept) && expected.equals(fingerprint);
    }

    /**
     * What a file must be newer than to meet {@code deadline}, the last one passed at a new baseline (#2718): the floor
     * of the miss this observation holds; else, for the deadline of a later day than the last one judged, that one and
     * what was credited: a file of one day never meets another day's deadline, on time or late, whatever the cadence.
     * Null for the same day: its file still meets its deadline, moved.
     */
    Instant floorOfBaseline(Expects e, Instant deadline) {
        if (streakFloor != null) return streakFloor;
        if (lastJudged == null || !e.dayOf(deadline).isAfter(e.dayOf(lastJudged))) return null;
        return DeliveryReplay.latest(lastJudged, consumedAt);
    }

    /** The same observation, the open streak's decision published under {@code key}. */
    Observation withDecisionKey(String key) {
        return new Observation(state, reason, fingerprint, baselineAt, lastJudged, replayedTo, consumedAt, streakSince,
            streakFloor, key);
    }
}

package io.lumnik.hub.connector.delivery;

import java.time.Instant;

/**
 * One endpoint's expected delivery, as persisted (#2274).
 *
 * @param baselineAt   no deadline at or before it is ever judged
 * @param lastJudged   the last deadline judged
 * @param replayedTo   the last run replayed, null before the first
 * @param consumedAt   the newest coverage credited, to a deadline or to ending a streak
 * @param streakSince  the first missed deadline of the open streak, null when {@code HEALTHY}; a {@code SUSPENDED}
 *                     observation keeps the streak it found open, for the resume to give back (#2574)
 * @param streakFloor  that deadline's floor: a coverage must be above it to end the streak
 * @param decisionKey  the durable key of the decision the open streak published, null when none is open
 */
record Observation(DeliveryState state, String reason, String fingerprint, Instant baselineAt,
                          Instant lastJudged, RunRef replayedTo, Instant consumedAt, Instant streakSince,
                          Instant streakFloor, String decisionKey) {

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

    /** The same observation, the open streak's decision published under {@code key}. */
    Observation withDecisionKey(String key) {
        return new Observation(state, reason, fingerprint, baselineAt, lastJudged, replayedTo, consumedAt, streakSince,
            streakFloor, key);
    }
}

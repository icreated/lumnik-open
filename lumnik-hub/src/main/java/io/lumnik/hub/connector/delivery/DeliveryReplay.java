package io.lumnik.hub.connector.delivery;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The spec's rules (#2274), with no I/O: a chronological replay of what lumnik saw. Each {@code Completed} run, in the
 * order {@code (started_at, id)}, first judges every deadline it started after, oldest first, then its own coverage
 * re-arms a missed streak.
 *
 * <ul>
 *   <li>Judging looks back: a deadline {@code D} is delivered by any coverage of the runs at or before the proof run
 *       in {@code (max(previous deadline, consumed), D]}.</li>
 *   <li>Re-arming never looks back: only the coverage the replayed run brings, and only above the streak's floor — a
 *       file read again is no delivery.</li>
 *   <li>A coverage is credited once ({@code consumed}).</li>
 *   <li>The replay stops at the first run that has not ended: a long run is never overtaken by a later one.</li>
 * </ul>
 */
final class DeliveryReplay {

    private DeliveryReplay() {}

    /** A streak that started: the decision to publish, the deadline it missed and the run that looked. */
    record Opened(Instant occurrence, Instant floor, RunFact proof) {}

    record Result(Observation after, List<Opened> opened) {}

    /**
     * @param earlier   {@code Completed} runs at or before {@code o.replayedTo()} whose coverage may still deliver a
     *                  deadline not judged yet
     * @param toReplay  the runs after {@code o.replayedTo()}, any status, in any order
     */
    static Result replay(Expects e, Observation o, List<RunFact> earlier, List<RunFact> toReplay) {
        if (o.state() == DeliveryState.SUSPENDED) return new Result(o, List.of());
        List<Instant> known = new ArrayList<>();
        for (RunFact r : earlier) if (r.completed() && r.coverage() != null) known.add(r.coverage());
        List<Opened> opened = new ArrayList<>();
        Observation now = o;
        for (RunFact r : toReplay.stream().sorted(Comparator.comparing(RunFact::ref)).toList()) {
            if (r.endedAt() == null) break;
            now = now.replayed(r.ref());
            if (!r.completed()) continue;
            if (r.coverage() != null) known.add(r.coverage());
            for (Instant d = e.firstDeadlineAfter(now.lastJudged()); d.isBefore(r.ref().startedAt());
                 d = e.firstDeadlineAfter(d)) {
                Instant floor = latest(e.previousDeadline(d), now.consumedAt());
                Instant delivered = newestIn(known, floor, d);
                if (delivered != null) {
                    now = now.healthy(delivered);
                } else if (now.state() != DeliveryState.MISSED) {
                    opened.add(new Opened(d, floor, r));
                    now = now.missedSince(d, floor);
                }
                now = now.judged(d);
            }
            if (now.state() == DeliveryState.MISSED && r.coverage() != null && r.coverage().isAfter(now.streakFloor())) {
                now = now.healthy(r.coverage());
            }
        }
        return new Result(now, List.copyOf(opened));
    }

    private static Instant latest(Instant a, Instant b) {
        return b == null || a.isAfter(b) ? a : b;
    }

    /** The newest of {@code known} in {@code (floor, deadline]}, null when none. */
    private static Instant newestIn(List<Instant> known, Instant floor, Instant deadline) {
        Instant newest = null;
        for (Instant k : known) {
            if (k.isAfter(floor) && !k.isAfter(deadline) && (newest == null || k.isAfter(newest))) newest = k;
        }
        return newest;
    }
}

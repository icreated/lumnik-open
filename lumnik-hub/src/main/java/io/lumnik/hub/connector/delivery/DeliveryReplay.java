package io.lumnik.hub.connector.delivery;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The spec's rules (#2274), with no I/O: a chronological replay of what lumnik saw. Each {@code Completed} run, in the
 * order {@code (started_at, id)}, first judges every deadline it started after, oldest first, then its own coverage
 * re-arms a missed streak. A {@code Partial} run that read its source to the end brings its file the same way, but
 * proves only what came (#2374): it credits the deadlines its files deliver, and stops at the first they do not while
 * none is missed — a run unsure of what it read never opens a miss. Inside an open streak such a deadline opens
 * nothing, so it judges it as a Completed run would, and its file may end the streak. Any other run judges nothing.
 *
 * <ul>
 *   <li>Judging looks back: a deadline {@code D} is delivered by any coverage of the runs at or before the proof run
 *       in {@code (max(previous deadline, consumed), D]}.</li>
 *   <li>Re-arming never looks back: only the coverage the replayed run brings, and only above the streak's floor — a
 *       file read again is no delivery.</li>
 *   <li>A coverage is credited once ({@code consumed}).</li>
 *   <li>A baseline whose file is still missing (#2718) is met as a streak is ended ({@link Observation#credited}).</li>
 *   <li>The replay stops at the first run that has not ended: a long run is never overtaken by a later one.</li>
 * </ul>
 */
final class DeliveryReplay {

    private DeliveryReplay() {}

    /** A streak that started: the decision to publish, the deadline it missed and the run that looked. */
    record Opened(Instant occurrence, Instant floor, RunFact proof) {}

    record Result(Observation after, List<Opened> opened) {}

    /**
     * @param earlier   runs that attest ({@link RunFact#attests}) at or before {@code o.replayedTo()} whose coverage
     *                  may still deliver a deadline not judged yet
     * @param toReplay  the runs after {@code o.replayedTo()}, any status, in any order
     */
    static Result replay(Expects e, Observation o, List<RunFact> earlier, List<RunFact> toReplay) {
        if (o.state() == DeliveryState.SUSPENDED) return new Result(o, List.of());
        List<Instant> known = new ArrayList<>();
        for (RunFact r : earlier) if (r.attests()) known.add(r.coverage());
        List<Opened> opened = new ArrayList<>();
        Observation now = o;
        for (RunFact r : toReplay.stream().sorted(Comparator.comparing(RunFact::ref)).toList()) {
            if (r.endedAt() == null) break;
            now = now.replayed(r.ref());
            if (!r.completed() && !r.attests()) continue;
            if (r.attests()) known.add(r.coverage());
            boolean judgedAll = true;
            for (Instant d = e.firstDeadlineAfter(now.lastJudged()); d.isBefore(r.ref().startedAt());
                 d = e.firstDeadlineAfter(d)) {
                Instant floor = latest(e.previousDeadline(d), now.consumedAt());
                Instant delivered = newestIn(known, floor, d);
                if (delivered != null) {
                    now = now.healthy(delivered);
                } else if (now.state() != DeliveryState.MISSED) {
                    if (!r.completed()) {
                        judgedAll = false;   // positive proof only: a Partial run never opens a miss
                        break;
                    }
                    opened.add(new Opened(d, floor, r));
                    now = now.missedSince(d, floor);
                }
                now = now.judged(d);
            }
            // a streak ends only once its deadlines before the run are judged: never one a later run would open again
            if (judgedAll && r.attests()) {
                now = now.state() == DeliveryState.MISSED && r.coverage().isAfter(now.streakFloor())
                    ? now.healthy(r.coverage()) : now.credited(e, r.coverage());
            }
        }
        return new Result(now, List.copyOf(opened));
    }

    /** The later of the two; {@code a} when {@code b} is null. */
    static Instant latest(Instant a, Instant b) {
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

package io.lumnik.hub.process;

import io.lumnik.hub.process.BandTable.Descent;
import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The step of a Process (on rows or on a metric) through its table of bands (#2301): it decides when its subject rises
 * to a higher band, stays silent while the subject stays in its band, and on a descent keeps the lower band, deciding
 * only under {@code descent: decide}. A {@code when} Process is the one-band case (#2287): it decides when its subject
 * enters the condition and is re-armed once the subject is seen outside. Pure, so every rule is a unit test.
 *
 * <p>A subject without a state is in no band: seen there, or its row gone. {@code INSIDE} was last seen in its band;
 * {@code UNKNOWN} has been unknown since the baseline and never seen in a band or in none, so what it is seen in next is
 * adopted in silence. An unknown observation (a null a line reads, a missing lookup row) changes nothing: it is not
 * « no band ».
 *
 * <p>A Process with {@code spec.hold} (#2435) decides once its condition has held continuously for the duration:
 * {@code HOLDING} keeps, since when, a subject seen inside that has not held it yet. It is in no band; leaving, or an
 * unknown value, owes nothing and starts the count again.
 */
public final class RowEntry {

    private RowEntry() {}

    public enum State { INSIDE, UNKNOWN, HOLDING }

    /**
     * What one observation says of a table: its rank (null: unknown; the bands' count: no band) and the bands'
     * verdicts, in order, up to the first that is not {@code FALSE} — whole on no band.
     */
    public record Observed(Integer rank, List<Verdict> membership) {}

    /** What a subject keeps: a state, in a declared table the band it is inside, and since when it holds (#2435). */
    public record Kept(State state, String band, Instant since) {
        public Kept {
            if (band != null && state != State.INSIDE) throw new IllegalArgumentException("a band is kept inside only");
            if ((since != null) != (state == State.HOLDING))
                throw new IllegalArgumentException("a start is kept while holding only");
        }

        public Kept(State state, String band) {
            this(state, band, null);
        }

        /** Inside since {@code since}, not held long enough yet. */
        public static Kept holding(Instant since) {
            return new Kept(State.HOLDING, null, since);
        }
    }

    /** What a step does: nothing, a rise to a higher band, or a descent that decides (a silent one is {@code NONE}). */
    public enum Move { NONE, RISE, DESCENT }

    /** The move, and what to keep afterwards; empty: no band. */
    public record Step(Move move, Optional<Kept> next) {
        public boolean decide() { return move != Move.NONE; }
    }

    /**
     * The step of a table (#2301). With {@code n} bands rank 0 is the highest and {@code n} is no band; what is kept
     * is that rank, a subject never known ({@code UNKNOWN}, or a band the table no longer names) adopting the
     * observation in silence. An unknown observation changes nothing; a rise decides; a descent keeps the lower rank
     * and decides only under {@link Descent#DECIDE}. A band reached from a band its {@code from} does not name is
     * taken in silence, either way (#2401).
     */
    public static Step step(Optional<Kept> before, Observed now, BandTable table) {
        if (now.rank() == null) return new Step(Move.NONE, before);
        int n = table.bands().size();
        Optional<Kept> reached = now.rank() == n ? Optional.empty()
            : Optional.of(new Kept(State.INSIDE, table.declared() ? table.bands().get(now.rank()).name() : null));
        Integer held = rank(before, table);
        if (held == null) return new Step(Move.NONE, reached);
        if (now.rank().equals(held)) return new Step(Move.NONE, before);
        // a band reached from a band its from does not name is taken in silence (#2401): one move, from the band left
        if (!table.decidesFrom(held, now.rank())) return new Step(Move.NONE, reached);
        if (now.rank() < held) return new Step(Move.RISE, reached);
        return new Step(table.descent() == Descent.DECIDE ? Move.DESCENT : Move.NONE, reached);
    }

    /**
     * The step of a {@code when} Process holding its condition for a duration (#2435), at {@code at}: held when the
     * subject has been inside since {@code heldBy} or before — asked only of a subject holding and still inside; null:
     * the duration cannot be counted on this row, an unknown. A subject entering starts holding in silence; holding long
     * enough decides, once; leaving, or an unknown value, ends the hold in silence — the next entry counts from zero.
     */
    public static Step step(Optional<Kept> before, Observed now, BandTable table, Instant at, Supplier<Instant> heldBy) {
        boolean holding = before.isPresent() && before.get().state() == State.HOLDING;
        if (now.rank() == null) return holding ? new Step(Move.NONE, Optional.empty()) : step(before, now, table);
        boolean inside = now.rank() == 0;
        if (holding) {
            Instant by = inside ? heldBy.get() : null;
            if (by == null) return new Step(Move.NONE, Optional.empty());
            return before.get().since().isAfter(by) ? new Step(Move.NONE, before)
                : new Step(Move.RISE, Optional.of(new Kept(State.INSIDE, null)));
        }
        if (inside && before.isEmpty()) return new Step(Move.NONE, Optional.of(Kept.holding(at)));
        return step(before, now, table);
    }

    /** The rank a kept state stands for; null: never known. A subject still holding is in no band yet (#2435). */
    static Integer rank(Optional<Kept> kept, BandTable table) {
        if (kept.isEmpty()) return table.bands().size();
        Kept k = kept.get();
        if (k.state() == State.HOLDING) return table.bands().size();
        if (k.state() == State.UNKNOWN) return null;
        if (!table.declared()) return 0;
        for (int i = 0; i < table.bands().size(); i++)
            if (table.bands().get(i).name().equals(k.band())) return i;
        return null;
    }
}

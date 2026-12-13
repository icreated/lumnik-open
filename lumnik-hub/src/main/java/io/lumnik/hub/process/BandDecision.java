package io.lumnik.hub.process;

import io.lumnik.hub.process.BandTable.Band;
import io.lumnik.hub.process.ProcessRuleEvaluator.Verdict;
import io.lumnik.hub.process.RowEntry.Kept;
import io.lumnik.hub.process.RowEntry.Observed;
import io.lumnik.hub.process.watch.WatchFingerprint;
import io.lumnik.hub.view.ViewFilter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * What a table's decision says (#2301): the band it speaks with, the payload's {@code band} object, and the columns its
 * evidence cites. Called on a step that decides only: a rise, or a descent under {@code descent: decide}. Pure.
 *
 * <p>{@code lines} are the parsed lines of each band, in the table's order, as {@link ProcessConsumer.Rule} holds them.
 */
final class BandDecision {

    private BandDecision() {}

    /** The band whose message and fields the decision uses: the band reached, or the default on no band. */
    static Band shown(BandTable t, Observed now) {
        return now.rank() == t.bands().size() ? t.otherwise() : t.bands().get(now.rank());
    }

    /**
     * The payload's {@code band}: the band reached and the one left, the move, the reached band's lines with their values;
     * on a descent the left band's lines again, and on a descent into no band each band's membership, in band order.
     */
    static Map<String, Object> of(BandTable t, List<List<ViewFilter>> lines, Optional<Kept> before, Observed now,
                                  Map<String, Object> row) {
        return of(t, lines, before, now, row, null);
    }

    /** {@link #of(BandTable, List, Optional, Observed, Map)}, a line reading the clock judged at {@code at} (#2409). */
    static Map<String, Object> of(BandTable t, List<List<ViewFilter>> lines, Optional<Kept> before, Observed now,
                                  Map<String, Object> row, Instant at) {
        int none = t.bands().size();
        int left = known(before, t);
        Map<String, Object> band = new LinkedHashMap<>();
        band.put("name", shown(t, now).name());
        band.put("from", before.map(Kept::band).orElse(t.otherwise().name()));
        band.put("move", now.rank() < left ? "rise" : "descent");
        band.put("lines", now.rank() == none ? List.of() : lines(t.bands().get(now.rank()), lines.get(now.rank()), row, at));
        if (now.rank() > left) {
            band.put("left", lines(t.bands().get(left), lines.get(left), row, at));
            if (now.rank() == none) {
                // a list, not an object: jsonb keeps no key order, and the bands' order is the table's
                List<Map<String, Object>> membership = new ArrayList<>();
                for (int i = 0; i < none; i++) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("band", t.bands().get(i).name());
                    m.put("state", state(now.membership().get(i)));
                    membership.add(m);
                }
                band.put("membership", membership);
            }
        }
        return band;
    }

    /**
     * The columns the evidence cites, in order: the lines' ({@link #read}), then the message's and the fields' columns.
     */
    static Set<String> cited(BandTable t, List<List<ViewFilter>> lines, Optional<Kept> before, Observed now) {
        Set<String> cited = read(t, lines, before, now);
        Band shown = shown(t, now);
        cited.addAll(MessageTemplate.placeholders(shown.message()));
        cited.addAll(shown.fields());
        return cited;
    }

    /**
     * The columns the decision's lines read, in order: the reached band's lines and the left band's, or every band's
     * lines on a descent into no band — each {@code OUTSIDE} is proven by them.
     */
    static Set<String> read(BandTable t, List<List<ViewFilter>> lines, Optional<Kept> before, Observed now) {
        Set<String> read = new LinkedHashSet<>();
        if (now.rank() == t.bands().size()) {
            lines.forEach(l -> read.addAll(WatchFingerprint.columnsRead(l)));
        } else {
            read.addAll(WatchFingerprint.columnsRead(lines.get(now.rank())));
            int left = known(before, t);
            if (left < now.rank()) read.addAll(WatchFingerprint.columnsRead(lines.get(left)));
        }
        return read;
    }

    /** Each line of {@code band} as written, whether it holds on {@code row} (null: it says nothing), and its values. */
    private static List<Map<String, Object>> lines(Band band, List<ViewFilter> parsed, Map<String, Object> row,
                                                   Instant at) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < parsed.size(); i++) {
            ViewFilter f = parsed.get(i);
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("line", band.when().get(i));
            line.put("holds", holds(ProcessRuleEvaluator.verdict(row, List.of(f), at)));
            line.put("values", values(WatchFingerprint.columnsRead(List.of(f)), row));
            out.add(line);
        }
        return out;
    }

    /**
     * A line's values, in its order — its column, then its {@code {column}} operand — each written as
     * {@link MessageTemplate#fields} writes a field. A list, not an object: jsonb keeps no key order.
     */
    private static List<Map<String, Object>> values(List<String> columns, Map<String, Object> row) {
        List<Map<String, Object>> out = new ArrayList<>();
        MessageTemplate.fields(columns, row).forEach((column, value) -> {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("column", column);
            v.put("value", value);
            out.add(v);
        });
        return out;
    }

    /** The rank kept before: a step decides only from a known state, so never null here. */
    private static int known(Optional<Kept> before, BandTable t) {
        return Objects.requireNonNull(RowEntry.rank(before, t), "a decision's previous state is a known rank");
    }

    /** A band's membership in the close's words: the observation's verdict on that band. */
    private static String state(Verdict v) {
        return switch (v) {
            case TRUE -> "INSIDE";
            case FALSE -> "OUTSIDE";
            case UNKNOWN -> "UNKNOWN";
        };
    }

    private static Boolean holds(Verdict v) {
        return switch (v) {
            case TRUE -> true;
            case FALSE -> false;
            case UNKNOWN -> null;
        };
    }
}

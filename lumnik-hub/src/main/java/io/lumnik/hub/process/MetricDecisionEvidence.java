package io.lumnik.hub.process;

import io.lumnik.hub.metric.Durations;
import io.lumnik.hub.metric.HeldBy;
import io.lumnik.hub.metric.HeldByNames;
import io.lumnik.hub.metric.Durations.Duration;
import io.lumnik.hub.metric.MetricColumns;
import io.lumnik.hub.metric.MetricColumns.Column;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.Measure.Formula;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.metric.PeriodColumns.PeriodColumn;
import io.lumnik.hub.metric.PeriodColumns.Role;
import io.lumnik.hub.metric.PeriodWindow;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.metric.StoredCitation.CitedColumn;
import io.lumnik.hub.metric.StoredCitation.Unfolded;
import io.lumnik.hub.process.MetricProcessFit.Fits;
import io.lumnik.hub.process.ProcessConsumer.Rule;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.process.watch.WatchFingerprint;
import io.lumnik.hub.process.watch.WatchTransition.Change;
import io.lumnik.hub.view.ViewFilter;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.function.Supplier;

/**
 * What a decision opened by a metric cites (#2213, spec §11): the generation it was read from, the whole group, the
 * condition as declared, the values it shows — its condition's, its message's and its fields' (#2305), each with its
 * unit and definition from the manifest, a formula unfolded (#2303), a periodic value with its window (#2304), never
 * from text a model wrote — a margin where one means something, since when it entered (the last generation the group
 * was definitely outside, or the period a {@code rearm} started), its disputed count, and its scope. Pure: what the
 * evaluation already holds at an entry.
 */
public final class MetricDecisionEvidence {

    /** The digits a margin's threshold may hold on each side of the point, written plainly. */
    private static final int PLAIN_DIGITS = 38;

    /** The key a cited value's {@code parts} are written under (#2362): what the app's « Pourquoi » shows once. */
    public static final String PARTS = Unfolded.PARTS;

    private MetricDecisionEvidence() {}

    /**
     * A metric's result as a decision cites it, what {@code lm inbox get} and the PWA read: its name and title, its
     * definition version, the generation, its {@code as_of} and {@code computed_at} as instants.
     */
    public static Map<String, Object> head(String name, String title, Object definitionVersion, Object generation, String asOf,
                                    String computedAt) {
        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put("name", name);
        metric.put("title", title);
        metric.put("definition_version", definitionVersion);
        metric.put("generation", generation);
        metric.put("as_of", asOf);
        metric.put("computed_at", computedAt);
        return metric;
    }

    /**
     * The evidence of {@code e}, read from {@code generation}. {@code periodGeneration} and {@code periodStarted} are
     * the watch's period after this generation's step (#2304): the generation of its last roll or baseline, and the
     * entries that moved forward there with their new anchors, in the watch's order. {@code citation} is the
     * evaluation's ({@link #citation}). {@code coverageAsOf} is the generation's coverage: written as
     * {@code metric.coverage_as_of} when a column cited reads a duration counted to it (#2330), never otherwise.
     *
     * <p>A rise cites the reached band's lines as its condition and its margin — a {@code when} Process's one band.
     * A descent of a table (#2301) cites neither, nor a « since »: its proof is the payload's {@code band}. The values
     * are what {@link BandDecision#cited} names.
     */
    public static Map<String, Object> of(Fits f, Citation citation, StoredProcess p, long generation,
                                         Instant asOf, Instant computedAt, Instant coverageAsOf, Change.Decide e,
                                         Long periodGeneration,
                                         SequencedMap<String, LocalDate> periodStarted) {
        Map<String, Object> point = e.point();
        Map<String, Object> metric = head(f.metric().name(), f.v().m().title(), f.metric().definitionVersion(), generation,
            asOf == null ? null : asOf.toString(), computedAt.toString());
        // the metric's by, in its order (#2225): an array, which the outbox's jsonb keeps in order — the subject below
        // is an object, whose keys jsonb sorts by length; an immutable copy, written once with the decision
        metric.put("by", List.copyOf(f.v().m().by()));

        Map<String, Object> subject = new LinkedHashMap<>();
        for (String key : f.keys()) subject.put(key, point.get(key));

        Rule rule = f.rule();
        // a rise is explained as an entry into the band reached; a descent cites no condition (#2301, Ruling 2)
        boolean rise = e.move() == RowEntry.Move.RISE;
        int rank = e.now().rank();
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("metric", metric);
        evidence.put("subject", subject);
        if (rise) evidence.put("condition", rule.table().bands().get(rank).when());
        Set<String> shown = shown(f, e);
        evidence.put("values", values(f.v(), citation, shown, point));
        withCoverage(metric, citation, shown, coverageAsOf);
        // on the reached band's lines (Ruling 3)
        Map<String, Object> margin = rise ? margin(rule.lines().get(rank), point) : null;
        if (margin != null) evidence.put("margin", margin);
        if (e.enteredSince() != null)   // a rise from no band only: a move between bands has no generation kept
            evidence.put("entered_since", enteredSince(p, e, periodGeneration, periodStarted));
        evidence.put("disputed", point.get(MetricCompiler.DISPUTED_COLUMN));
        evidence.put("scope", p.scope());
        return evidence;
    }

    /**
     * {@code metric.coverage_as_of} (#2330): written on {@code head} only when {@code coverageAsOf} is held and a
     * column of {@code shown} reads a duration counted to it. A watch's decision and a period's close write it so.
     */
    public static void withCoverage(Map<String, Object> head, Citation citation, Collection<String> shown,
                                    Instant coverageAsOf) {
        if (coverageAsOf != null && shown.stream().anyMatch(c -> citation.durations(c).coverage()))
            head.put("coverage_as_of", coverageAsOf.toString());
    }

    /**
     * {@code metric.as_of_held_by} (#2400): the source holding the result's date, frozen with the decision as opaque ids
     * ({@link HeldByNames#ids}) — never a name, which a reader of another scope, a webhook or an Export would see. The
     * inbox names it at read time to a caller who may read that source. Nothing when the generation stored none.
     * Returns {@code evidence}.
     */
    public static Map<String, Object> withHeldBy(Map<String, Object> evidence, HeldBy heldBy) {
        Map<String, String> ids = HeldByNames.ids(heldBy);
        if (ids != null && evidence.get("metric") instanceof Map<?, ?> head) {
            @SuppressWarnings("unchecked") Map<String, Object> metric = (Map<String, Object>) head;
            metric.put(HELD_BY, ids);
        }
        return evidence;
    }

    /** The key {@link #withHeldBy} writes under the evidence's {@code metric}. */
    public static final String HELD_BY = "as_of_held_by";

    /** {@code v}'s evaluation-held {@link Citation}: its citation built from {@code v} at the first ask. */
    public static Citation citation(Validated v) {
        return new Citation(v, () -> StoredCitation.of(v));
    }

    /**
     * What one evaluation of {@code v} keeps for its decisions: {@code v}'s citation, which a decision's evidence
     * unfolds a formula from (#2303), built by {@code build} at the first ask, then kept; and, per column cited, what
     * the durations it reads add to it (#2330), worked out at the first decision that cites it. Held where the
     * evaluation is and asked on its one thread — never built once per decision, never kept in a value that outlives
     * the evaluation.
     */
    public static final class Citation implements Supplier<StoredCitation> {
        private final Validated v;
        private final Supplier<StoredCitation> build;
        private final Map<String, CitedDurations> durations = new HashMap<>();
        private StoredCitation made;

        Citation(Validated v, Supplier<StoredCitation> build) {
            this.v = v;
            this.build = build;
        }

        @Override
        public StoredCitation get() {
            if (made == null) made = build.get();
            return made;
        }

        /** What the durations {@code column} reads add to its citation. */
        CitedDurations durations(String column) {
            return durations.computeIfAbsent(column, this::cite);
        }

        /**
         * A measure's and a periods column's definition already end with their clauses; an across or an over_time
         * column's words name no duration its measure reads, so its clauses follow them. A key and the disputed count
         * read none.
         */
        private CitedDurations cite(String column) {
            List<Duration> read = MetricCompiler.durationsCited(v, column);
            boolean worded = v.m().measures().containsKey(column) || v.periodColumn(column).isPresent();
            return new CitedDurations(worded ? "" : MetricCompiler.durationClauses(v, read),
                read.stream().anyMatch(d -> d.open() == Durations.Open.COVERAGE));
        }
    }

    /**
     * What the durations a cited column reads add to it (#2330): the clauses its words end with when they name none
     * themselves, and whether one counts its open lines to the coverage.
     */
    record CitedDurations(String clauses, boolean coverage) {}

    /**
     * Since when the group entered. Under {@code rearm}, a group never seen outside since its period started at
     * {@code periodGeneration} entered in that period: the entries that rolled there, each from its new anchor, as an
     * array in the watch's order — every one, though the Process may read it no more (a message or a field read no
     * more changes no fingerprint, so keeps the watch): it is what reset the group. Otherwise, after a baseline (no
     * entry moved), and always under {@code continue}: the last generation it was definitely outside.
     */
    private static Map<String, Object> enteredSince(StoredProcess p, Change.Decide e, Long periodGeneration,
                                                    SequencedMap<String, LocalDate> periodStarted) {
        if (p.roll() == Roll.REARM && periodGeneration != null && e.enteredSince() < periodGeneration
            && !periodStarted.isEmpty()) {
            List<Map<String, Object>> started = new ArrayList<>();
            periodStarted.forEach((entry, start) -> {
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("entry", entry);
                one.put("start", start.toString());
                started.add(one);
            });
            return Map.of("period_started", started);
        }
        return Map.of("last_outside_generation", e.enteredSince());
    }

    /**
     * What any decision of the Process may show (#2305), each column once: the condition's, then its message's, then
     * its declared fields'. A table of bands (#2301) reads every band's lines, then each band's message and fields, then
     * the default's. A key the message or the fields name is the group's, cited in the subject; the disputed count is
     * the evidence's own {@code disputed}. What the fit and a period's close read; one decision cites
     * {@link BandDecision#cited}.
     */
    public static Set<String> cited(Validated v, Rule rule) {
        Set<String> cited = new LinkedHashSet<>();
        rule.lines().forEach(lines -> cited.addAll(WatchFingerprint.columnsRead(lines)));
        List<String> shown = new ArrayList<>();
        for (BandTable.Band band : rule.table().worded()) {
            shown.addAll(MessageTemplate.placeholders(band.message()));
            shown.addAll(band.fields());
        }
        List<String> keys = MetricColumns.keys(v);
        for (String column : shown)
            if (!keys.contains(column) && !column.equals(MetricCompiler.DISPUTED_COLUMN)) cited.add(column);
        return cited;
    }

    /**
     * {@code e}'s columns ({@link BandDecision#cited}), as a metric cites them: a key or the disputed count its words
     * show, and no line this decision cites reads ({@link BandDecision#read}), stays in the subject or in
     * {@code disputed} — another band's line reading it does not cite it.
     */
    private static Set<String> shown(Fits f, Change.Decide e) {
        Rule rule = f.rule();
        Set<String> read = BandDecision.read(rule.table(), rule.lines(), e.before(), e.now());
        Set<String> cited = BandDecision.cited(rule.table(), rule.lines(), e.before(), e.now());
        cited.removeIf(c -> (f.keys().contains(c) || c.equals(MetricCompiler.DISPUTED_COLUMN)) && !read.contains(c));
        return cited;
    }

    /**
     * Each column cited, with its unit and its definition: a measure's unfolded (#2303) — a formula with every measure
     * it reads, and the {@code parts} it joins (#2362) — an entry's formula too, any other as the Ask cites it, with no
     * parts. A periods column (#2304) — a side, a formula, a bound, the days, the coverage — is cited with the window
     * its entry was cut at in this point (spec « The proof »): its definition followed by both intervals, the complete
     * days and the coverage, its last part (its entry's rule) by the same, and the same as a {@code window} object;
     * with no coverage, its rule alone. The metric's {@code citation} ({@link #citation}) is asked only when a formula
     * is cited: the only columns it unfolds.
     */
    public static List<Map<String, Object>> values(Validated v, Citation citation, Set<String> columns,
                                                   Map<String, Object> point) {
        StoredCitation unfolds = columns.stream().anyMatch(c -> v.m().measures().get(c) instanceof Formula
            || v.periodColumn(c).filter(p -> p.role() == Role.FORMULA).isPresent()) ? citation.get() : null;
        List<Map<String, Object>> values = new ArrayList<>();
        for (String column : columns) {
            Column c = MetricColumns.column(v, column);
            Unfolded unfolded = unfolds == null ? null : unfolds.unfolding(column);
            String definition = unfolded != null ? unfolded.definition() : CitedColumn.words(c.definition(), c.meaning());
            String clauses = citation.durations(column).clauses();
            if (!clauses.isEmpty()) definition += clauses;   // a key's words are none, and stay so
            PeriodColumn period = v.periodColumn(column).orElse(null);
            PeriodWindow window = period == null ? null : window(period.entry(), point);
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("column", column);
            value.put("value", point.get(column));
            value.put("unit", c.unit());
            if (window == null) value.put("definition", definition);
            else window.cite(value, period.entry(), definition);
            // #2362: the parts an unfolded definition joins, so a reader shows each part once. Only a formula has parts,
            // and its definition holds its durations' clauses already: none is added above. A periods formula's last
            // part, its entry's rule, carries the window: one entry's window is never taken for another's
            if (unfolded != null && !unfolded.parts().isEmpty()) value.put(PARTS, unfolded.partsAfter(window));
            values.add(value);
        }
        return values;
    }

    /**
     * The window {@code entry} was cut at in {@code point}: its four bounds as the point holds them, its complete days,
     * and its coverage as an instant in UTC, as the evidence writes every instant (the build's jsonb writes it in the
     * session's zone). Null when the point holds no coverage — every column of the entry empty — never a window of
     * nulls.
     */
    private static PeriodWindow window(String entry, Map<String, Object> point) {
        for (String field : PeriodWindow.FIELDS)
            if (point.get(entry + "_" + field) == null) return null;
        return new PeriodWindow(date(point, entry, "current_start"), date(point, entry, "current_end"),
            date(point, entry, "previous_start"), date(point, entry, "previous_end"),
            new BigDecimal(point.get(entry + "_days").toString()).intValueExact(),
            OffsetDateTime.parse(point.get(entry + "_coverage_as_of").toString()).toInstant());
    }

    private static LocalDate date(Map<String, Object> point, String entry, String bound) {
        return LocalDate.parse(point.get(entry + "_" + bound).toString());
    }

    /**
     * How far inside the group is, for one ordering filter against a number only (spec §11): a class, an equality, a
     * substring, several filters or a {@code {column}} operand have no universal margin, and none is invented. Null
     * when there is none.
     */
    private static Map<String, Object> margin(List<ViewFilter> when, Map<String, Object> point) {
        if (when.size() != 1) return null;
        ViewFilter filter = when.getFirst();
        BigDecimal threshold = filter.ordering() && filter.operandColumn() == null ? filter.numericOperand() : null;
        // written plainly, at most 38 digits each side of the point, the bound = compares by (#1338): 1e2 is 100, but
        // 1e-9999 or 1e9999, which compare, would write ten thousand digits into every decision
        if (threshold == null || threshold.scale() > PLAIN_DIGITS || threshold.precision() - threshold.scale() > PLAIN_DIGITS)
            return null;
        threshold = threshold.setScale(Math.max(threshold.scale(), 0));   // 1e2 is written 100, never 1E+2
        BigDecimal value = switch (point.get(filter.column())) {
            case BigDecimal d -> d;
            case Long count -> BigDecimal.valueOf(count);   // _disputed
            case null, default -> null;
        };
        if (value == null) return null;
        BigDecimal distance = filter.op().startsWith("<") ? threshold.subtract(value) : value.subtract(threshold);
        Map<String, Object> margin = new LinkedHashMap<>();
        margin.put("column", filter.column());
        margin.put("operator", filter.op());
        margin.put("threshold", threshold);
        margin.put("value", value);
        margin.put("distance_inside", distance.signum() == 0 ? BigDecimal.ZERO : distance);   // 0, never 0.00 or 0E-7
        return margin;
    }
}

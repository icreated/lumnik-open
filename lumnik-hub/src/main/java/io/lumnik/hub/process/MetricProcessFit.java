package io.lumnik.hub.process;

import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.metric.CompiledRules;
import io.lumnik.hub.metric.MetricColumns;
import io.lumnik.hub.metric.MetricColumns.Column;
import io.lumnik.hub.metric.MetricColumns.Kind;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.PeriodColumns.PeriodColumn;
import io.lumnik.hub.process.ProcessConsumer.Rule;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.process.watch.PublishedPoints;
import io.lumnik.hub.process.watch.WatchFingerprint;
import io.lumnik.hub.process.watch.WatchTransition.Anchor;
import io.lumnik.hub.view.ViewFilter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Whether a Process fits the metric it watches, as the metric now is (#2212, spec §6). One check, two uses: the apply
 * door refuses an unfit Process; an evaluation suspends one, with the same reason, never a dead letter per publish.
 * No metric or entity door is ever refused for a Process on a metric: a metric shared by every tenant cannot wait on one
 * tenant's Process (an Entity apply is, for a row Process's roll: {@link RowRollFit}). Each reason says structure,
 * never a value.
 */
@ApplicationScoped
public class MetricProcessFit {

    /** A {@code roll} on a Process that reads no column of a periods entry (#2304): an option doing nothing. */
    static final String ROLL_DOES_NOTHING =
        "spec.roll: the Process reads no column of a periods entry; roll would do nothing";

    /** What a Process declares when it reads a period (#2304): the two rules, as both sentences below end. */
    private static final String ROLL_CHOICE = "declare roll: rearm (a new period starts every subject outside) or roll: "
        + "continue (the state crosses the period)";

    /** A Process on a metric reading a periods column without a {@code roll}; {@code %s}: the column, then the entry. */
    private static final String ROLL_REQUIRED = "spec.roll is required: the Process reads %s, a column of the periods "
        + "entry %s; " + ROLL_CHOICE;

    /**
     * A row Process reading a window joined from a periods entry without a {@code roll} (#2304); {@code %s}: the Entity's
     * column, the entry, then the metric.
     */
    static final String ROLL_REQUIRED_JOINED = "spec.roll is required: the Process reads %s, joined from the periods "
        + "entry %s of %s; " + ROLL_CHOICE;

    /**
     * A row Process reading a column joined from a metric this tenant cannot read or parse (#2304); {@code %s}: the
     * Process's path, the Entity's column, then the metric.
     */
    static final String JOIN_UNREADABLE = "%s reads %s, joined from the metric %s, whose definition this tenant cannot "
        + "read: whether it is a period's window is unknown; apply the metric first";

    @Inject MetricStore metrics;
    @Inject MetricViewCompiler compiler;

    /** What the check found. */
    public sealed interface Fit permits Fits, Unfit {}

    /**
     * It fits: the metric, as validated now, and the Process's rule, parsed once — its {@code when} or its table of
     * bands (#2301). {@code periodEntries} are the periods entries whose columns the Process reads (#2304), in the
     * order it cites them, each once. {@code keys} are the metric's group keys: built once per evaluation, never once
     * per decision. {@code rules} are those the metric's stored version was compiled by ({@link CompiledRules}).
     */
    public record Fits(StoredMetric metric, Validated v, Rule rule, List<String> periodEntries, List<String> keys,
                       List<String> rules) implements Fit {

        public Fits(StoredMetric metric, Validated v, Rule rule, List<String> periodEntries) {
            this(metric, v, rule, periodEntries, MetricColumns.keys(v), List.of());
        }

        Fits compiledBy(List<String> rules) {
            return new Fits(metric, v, rule, periodEntries, keys, rules);
        }

        /** Whether two generations compare for this Process on this metric (spec §10). */
        public WatchFingerprint fingerprint() {
            return WatchFingerprint.of(v, rule, rules);
        }

        /**
         * Each periods entry the Process reads (#2304), in its order, with its rule and its anchor in the generation
         * {@code points} reads: what its watch rolls on.
         */
        public SequencedMap<String, Anchor> anchors(PublishedPoints points) {
            SequencedMap<String, Anchor> anchors = new LinkedHashMap<>();
            points.anchors(periodEntries).forEach((entry, start) -> anchors.put(entry,
                new Anchor(MetricCompiler.periodsRule(v, v.m().periods().entries().get(entry)), start)));
            return anchors;
        }
    }

    /** It does not: why, as a refusal or a suspension says it. */
    public record Unfit(String reason) implements Fit {}

    /**
     * The check of an evaluation, an enable or a period's capture, which has no caller: it reads every scope of the
     * tenant. #2512: and the units the Process was written against — a column it compares whose unit moved since, the
     * metric applied again in another one, makes it unfit until the Process is applied again; its apply records them
     * anew, so never asks. A unit given since to a column it recorded none for moves no number: filled in, so its next
     * move is judged (as an Entity's apply fills a row Process's, #2484). A Process applied before it recorded nothing
     * of its metric's units: not judged. An unfit Process suspends its evaluation, an enable, and a period's capture.
     */
    public Fit check(Connection c, long tenant, StoredProcess p) {
        Fit fit = check(c, tenant, p, scope -> true);
        if (!(fit instanceof Fits fits)) return fit;
        Vocabulary units = fits.v().e().vocabulary();   // its metric's owner's (#2541), as it is read
        Optional<Map<String, UnitRef>> recorded = ProcessUnits.recorded(c, tenant, p.name(), units);
        if (recorded.isEmpty()) return fits;
        List<ViewFilter> conds = fits.rule().conds();
        Map<String, UnitRef> now = ProcessUnits.snapshot(conds, fits.v());
        Optional<ProcessUnits.Changed> moved = ProcessUnits.changed(conds, recorded.get(), now, units);
        if (moved.isPresent())
            return new Unfit("spec.on.metric: " + p.onMetric() + " changed the unit of a column the Process compares: "
                + moved.get().sentence() + " — apply the Process again with its thresholds in the new unit");
        ProcessUnits.fill(c, tenant, p.name(), recorded.get(), now);
        return fits;
    }

    /**
     * The check, on the metric this tenant reads under the Process's {@code on.metric}, read on {@code c}. {@code reads}
     * says whether the caller holds a scope: a metric in one it does not is answered as no metric at all.
     */
    public Fit check(Connection c, long tenant, StoredProcess p, Predicate<String> reads) {
        StoredMetric m = metrics.find(c, tenant, p.onMetric()).orElse(null);
        Fit fit = fit(m, () -> MetricValidator.validate(MetricManifestParser.INSTANCE.parse(m.yaml()),
            compiler.columnsOf(c, tenant, m.entity(), m.owner())), p, reads);   // its owner's units (#2541)
        if (!(fit instanceof Fits fits)) return fit;
        return fits.compiledBy(CompiledRules.stored(c, tenant, m.name(), m.definitionVersion()));
    }

    /**
     * The pure check, in the spec's order: the metric (known to the caller, valid, materialised, compiling), its groups
     * (no period), its scope, then each column the Process reads — the condition's, the message's placeholders, the
     * fields; for a table of bands (#2301), each band's in turn under its own path, then the default's message and
     * fields. A metric in a scope the caller does not read is answered as one that is not there: a bound caller learns
     * nothing of it, not even that it exists, as every manifest door answers (#2212 security review).
     */
    public static Fit fit(StoredMetric metric, Supplier<Validated> validated, StoredProcess p, Predicate<String> reads) {
        String name = p.onMetric();
        if (metric == null || !reads.test(metric.scope())) return new Unfit("spec.on.metric: no metric named " + name);
        // before any word of its state or its structure: a suspension's reason is listed to whoever holds the
        // Process's scope, and a metric that left it says that much only; its scope is not named either
        if (!p.scope().equals(metric.scope()))
            return new Unfit("spec.scope must be the scope of " + name + ": a decision shows the metric's values");
        if (!"valid".equals(metric.status()))
            return new Unfit("spec.on.metric: " + name + " is invalid; a Process watches a valid metric");
        if (!metric.materialize())
            return new Unfit("spec.on.metric: " + name + " is not materialised; a Process watches what a metric "
                + "publishes (materialize: true)");
        Validated v;
        try {
            v = validated.get();
        } catch (IllegalArgumentException | NotFoundException e) {
            // the entity this tenant reads no longer carries what the metric reads: the metric's own lifecycle says it
            return new Unfit("spec.on.metric: " + name + " no longer compiles over its entity");
        }
        if (v.m().grain() != null) {
            String unit = v.m().grain().unit();
            return new Unfit("spec.on.metric: " + name + " groups by a period (" + unit + "); a Process watches a "
                + "metric without one: declare one without the " + unit);
        }
        // a when is the one-band case of a table (#2301): its paths stay spec.when and spec.emit.*
        BandTable table = p.table();
        List<List<ViewFilter>> lines = new ArrayList<>();
        List<BandTable.Band> worded = table.worded();
        for (int i = 0; i < worded.size(); i++) {
            BandTable.Band band = worded.get(i);
            boolean isDefault = i == table.bands().size();   // the default has no lines
            String at = !table.declared() ? "spec." : isDefault ? "spec.default." : "spec.bands[" + i + "].";
            if (!isDefault) {
                List<ViewFilter> parsed = new ArrayList<>();
                for (String raw : band.when()) {
                    ViewFilter f;
                    try {
                        f = ViewFilter.parseProcessCondition(raw);
                    } catch (IllegalArgumentException e) {
                        return new Unfit(at + "when: " + e.getMessage());
                    }
                    Optional<String> refused = condition(v, name, at + "when", f);
                    if (refused.isPresent()) return new Unfit(refused.get());
                    parsed.add(f);
                }
                lines.add(List.copyOf(parsed));
            }
            Optional<String> refused = words(v, name, table.declared() ? at : "spec.emit.", band);
            if (refused.isPresent()) return new Unfit(refused.get());
        }
        Rule rule = Rule.of(p, lines);
        List<String> entries = new ArrayList<>();
        String first = null;
        for (String column : MetricDecisionEvidence.cited(v, rule)) {
            String entry = periodEntry(v, column);
            if (entry == null) continue;
            if (first == null) first = column;
            if (!entries.contains(entry)) entries.add(entry);
        }
        if (entries.isEmpty() && p.roll() != null)
            return new Unfit(ROLL_DOES_NOTHING);
        if (!entries.isEmpty() && p.roll() == null)
            return new Unfit(ROLL_REQUIRED.formatted(first, entries.getFirst()));
        return new Fits(metric, v, rule, List.copyOf(entries));
    }

    /** A band's message placeholders, then its fields, each a column of the metric's row; {@code at} ends with a dot. */
    private static Optional<String> words(Validated v, String name, String at, BandTable.Band band) {
        for (String placeholder : MessageTemplate.placeholders(band.message()))
            if (column(v, placeholder).isEmpty())
                return Optional.of(at + "message: {" + placeholder + "} is not a column of " + name);
        for (String field : band.fields())
            if (column(v, field).isEmpty()) return Optional.of(at + "fields: " + field + " is not a column of " + name);
        return Optional.empty();
    }

    /** The periods entry the column belongs to, null for any other column. */
    private static String periodEntry(Validated v, String column) {
        return v.periodColumn(column).map(PeriodColumn::entry).orElse(null);
    }

    /**
     * One filter against the metric's row, refused under {@code at}: its columns exist, a class is compared to a
     * declared label, text is never ordered.
     */
    private static Optional<String> condition(Validated v, String name, String at, ViewFilter f) {
        Optional<Column> column = column(v, f.column());
        if (column.isEmpty()) return Optional.of(at + ": " + f.column() + " is not a column of " + name);
        Kind kind = column.get().kind();
        if (f.clock() != null)
            return Optional.of(at + ": " + f.column() + " " + f.op() + " " + f.clock().text() + " reads the clock: a "
                + "Process on a metric decides when a result is published, not as time passes — watch the rows of an "
                + "Entity instead");
        if (f.operandColumn() != null) {
            Optional<Column> operand = column(v, f.operandColumn());
            if (operand.isEmpty()) return Optional.of(at + ": " + f.operandColumn() + " is not a column of " + name);
            if (f.operandColumn().equals(f.column()))
                return Optional.of(at + ": " + f.column() + " is compared with itself");
            // a key and a class are both text; a number, a date and a text never compare: the verdict would stay unknown
            Kind other = operand.get().kind();
            if (family(kind) != family(other))
                return Optional.of(at + ": " + f.column() + " is a " + kind.stored() + " and " + f.operandColumn()
                    + " a " + other.stored() + " of " + name + ": they cannot be compared");
        }
        if (f.ordering() && (kind == Kind.TEXT || kind == Kind.LABEL))
            return Optional.of(at + ": an ordering on " + f.column() + " is refused: it is text (a key or a class) of "
                + name);
        List<String> labels = column.get().labels();
        if (kind == Kind.LABEL && "=".equals(f.op()) && f.operandColumn() == null && !labels.contains(f.value()))
            return Optional.of(at + ": " + f.column() + " is a class of " + name + ": its labels are "
                + String.join(", ", labels));
        return Optional.empty();
    }

    /** What compares with what: a key and a class are both text. */
    private static Kind family(Kind kind) {
        return kind == Kind.LABEL ? Kind.TEXT : kind;
    }

    /** The column of the metric's row, if there is one. */
    private static Optional<Column> column(Validated v, String name) {
        try {
            return Optional.of(MetricColumns.column(v, name));
        } catch (IllegalArgumentException notAColumn) {
            return Optional.empty();
        }
    }
}

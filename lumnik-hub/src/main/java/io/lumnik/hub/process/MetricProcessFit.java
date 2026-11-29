package io.lumnik.hub.process;

import io.lumnik.hub.metric.MetricColumns;
import io.lumnik.hub.metric.MetricColumns.Column;
import io.lumnik.hub.metric.MetricColumns.Kind;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.process.watch.WatchFingerprint;
import io.lumnik.hub.view.ViewFilter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Whether a Process fits the metric it watches, as the metric now is (#2212, spec §6). One check, two uses: the apply
 * door refuses an unfit Process; an evaluation suspends one, with the same reason, never a dead letter per publish.
 * No metric or entity door is ever refused for a Process: a metric shared by every tenant cannot wait on one tenant's
 * Process. Each reason says structure, never a value.
 */
@ApplicationScoped
public class MetricProcessFit {

    @Inject MetricStore metrics;
    @Inject MetricViewCompiler compiler;

    /** What the check found. */
    public sealed interface Fit permits Fits, Unfit {}

    /** It fits: the metric, as validated now, and the Process's condition, parsed once. */
    public record Fits(StoredMetric metric, Validated v, List<ViewFilter> when) implements Fit {

        /** Whether two generations compare for this Process on this metric (spec §10). */
        public WatchFingerprint fingerprint() {
            return WatchFingerprint.of(v, when);
        }
    }

    /** It does not: why, as a refusal or a suspension says it. */
    public record Unfit(String reason) implements Fit {}

    /** The check of an evaluation, which has no caller: it reads every scope of the tenant. */
    public Fit check(Connection c, long tenant, StoredProcess p) {
        return check(c, tenant, p, scope -> true);
    }

    /**
     * The check, on the metric this tenant reads under the Process's {@code on.metric}, read on {@code c}. {@code reads}
     * says whether the caller holds a scope: a metric in one it does not is answered as no metric at all.
     */
    public Fit check(Connection c, long tenant, StoredProcess p, Predicate<String> reads) {
        StoredMetric m = metrics.find(c, tenant, p.onMetric()).orElse(null);
        return fit(m, () -> MetricValidator.validate(MetricManifestParser.INSTANCE.parse(m.yaml()),
            compiler.columnsOf(c, tenant, m.entity())), p, reads);
    }

    /**
     * The pure check, in the spec's order: the metric (known to the caller, valid, materialised, compiling), its groups
     * (no period), its scope, then each column the Process reads — the condition's, the message's placeholders, the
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
        List<ViewFilter> when = new ArrayList<>();
        for (String raw : p.when()) {
            ViewFilter f;
            try {
                f = ViewFilter.parseProcessCondition(raw);
            } catch (IllegalArgumentException e) {
                return new Unfit("spec.when: " + e.getMessage());
            }
            Optional<String> refused = condition(v, name, f);
            if (refused.isPresent()) return new Unfit(refused.get());
            when.add(f);
        }
        for (String placeholder : MessageTemplate.placeholders(p.emitMessage()))
            if (column(v, placeholder).isEmpty())
                return new Unfit("spec.emit.message: {" + placeholder + "} is not a column of " + name);
        for (String field : p.emitFields())
            if (column(v, field).isEmpty()) return new Unfit("spec.emit.fields: " + field + " is not a column of " + name);
        return new Fits(metric, v, List.copyOf(when));
    }

    /** One filter against the metric's row: its columns exist, a class is compared to a declared label, text is never ordered. */
    private static Optional<String> condition(Validated v, String name, ViewFilter f) {
        Optional<Column> column = column(v, f.column());
        if (column.isEmpty()) return Optional.of("spec.when: " + f.column() + " is not a column of " + name);
        Kind kind = column.get().kind();
        if (f.operandColumn() != null) {
            Optional<Column> operand = column(v, f.operandColumn());
            if (operand.isEmpty()) return Optional.of("spec.when: " + f.operandColumn() + " is not a column of " + name);
            if (f.operandColumn().equals(f.column()))
                return Optional.of("spec.when: " + f.column() + " is compared with itself");
            // a key and a class are both text; a number, a date and a text never compare: the verdict would stay unknown
            Kind other = operand.get().kind();
            if (family(kind) != family(other))
                return Optional.of("spec.when: " + f.column() + " is a " + kind.stored() + " and " + f.operandColumn()
                    + " a " + other.stored() + " of " + name + ": they cannot be compared");
        }
        if (f.ordering() && (kind == Kind.TEXT || kind == Kind.LABEL))
            return Optional.of("spec.when: an ordering on " + f.column() + " is refused: it is text (a key or a class) of "
                + name);
        List<String> labels = column.get().labels();
        if (kind == Kind.LABEL && "=".equals(f.op()) && f.operandColumn() == null && !labels.contains(f.value()))
            return Optional.of("spec.when: " + f.column() + " is a class of " + name + ": its labels are "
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

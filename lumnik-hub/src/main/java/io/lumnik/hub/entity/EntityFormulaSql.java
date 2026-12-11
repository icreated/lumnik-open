package io.lumnik.hub.entity;

import io.lumnik.common.text.Text;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricUnits;
import io.lumnik.hub.metric.MetricValidator;

import java.sql.Connection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;

/**
 * #2300: an Entity's formulas, computed by its view on each row from the columns the row already holds. The body is
 * wrapped once, its columns kept; a formula is the metrics' formula SQL (a division is decimal, by zero empty), so an
 * empty operand leaves it empty. The apply refuses what the view could not compute honestly: an operand that is not a
 * number, units that do not hold ({@link MetricUnits#checkStrict}), an expansion past {@link MetricCompiler#MAX_SQL}.
 * A joined metric's re-apply asks the units again ({@link #unitsBroken(Connection, long, EntityManifest)}).
 */
public final class EntityFormulaSql {

    private EntityFormulaSql() {
    }

    /**
     * {@code body} with each formula after its columns, in declared order. A formula another reads is expanded inline,
     * in parentheses, never read by its alias: a column of the same SELECT cannot name another. Each formula's SQL is
     * held to {@link MetricCompiler#MAX_SQL}, and so is what they add together, the refusal naming the formula that
     * passes it.
     */
    static String wrap(EntityManifest m, String body) {
        Map<String, String> done = new HashMap<>();
        StringBuilder select = new StringBuilder("SELECT f.*");
        for (String name : m.formulas().keySet()) {
            select.append(", ").append(sql(m, name, done)).append(" AS ").append(quoteIdent(name));
            if (select.length() > MetricCompiler.MAX_SQL)
                throw new FormulaRefusedException("formulas." + name
                    + ": the formulas up to this one expand past 64 KiB of SQL together; declare fewer formulas or "
                    + "reference fewer");
        }
        return select.append("\nFROM (").append(body).append(") f").toString();
    }

    /** One formula's SQL; a formula over formulas doubles at each step, so the first one past the limit is refused. */
    private static String sql(EntityManifest m, String name, Map<String, String> done) {
        String known = done.get(name);
        if (known != null) return known;
        String sql = MetricCompiler.sql(m.formulas().get(name).expr(), ref ->
            m.formulas().containsKey(ref) ? "(" + sql(m, ref, done) + ")" : "f." + quoteIdent(ref));
        if (sql.length() > MetricCompiler.MAX_SQL)
            throw new FormulaRefusedException("formulas." + name
                + ": the formula expands past 64 KiB of SQL; reference fewer formulas");
        done.put(name, sql);
        return sql;
    }

    /**
     * What the apply of {@code m} requires of its formulas, on the apply's transaction: every operand a number, as the
     * view types it ({@code sources}: what the compile reads), then no more than one window read, then units that hold, the joined measures' units read
     * from their metrics' citations.
     */
    static void preflight(Connection c, long tenant, EntityManifest m, EntityViewCompiler.Sources sources) {
        for (Map.Entry<String, EntityManifest.Formula> e : m.formulas().entrySet())
            for (String operand : e.getValue().operands())
                if (!m.formulas().containsKey(operand))
                    MetricValidator.notANumber(operand, typeOf(m, sources, operand), m.name()).ifPresent(why -> {
                        throw new FormulaRefusedException("formulas." + e.getKey() + ".formula: " + why);
                    });
        Map<String, MetricManifest> metrics = sources.manifests();
        for (String formula : m.formulas().keySet())
            JoinedWindows.mixed(m, formula, metrics).ifPresent(why -> {
                throw new FormulaRefusedException(why);
            });
        unitsBroken(c, tenant, m).ifPresent(why -> {
            throw new FormulaRefusedException(why);
        });
    }

    /**
     * Whether {@code m}'s formulas hold their units, each joined measure's read from its metric's newest citation: the
     * first refusal's text, empty when every formula holds (or it has none). A joined metric's re-apply asks it after
     * compiling on its transaction (#2300): the newest citation is then the one it is about to commit.
     */
    public static Optional<String> unitsBroken(Connection c, long tenant, EntityManifest m) {
        if (m.formulas().isEmpty()) return Optional.empty();
        OperandUnits cited = operandUnits(c, tenant, m);
        return unitsBroken(m, cited.units(), cited.unitless());
    }

    /**
     * The type the view gives a column a formula reads: a fused column's ({@link EntityViewCompiler#fusedType}), a
     * looked-up column's own, a joined measure's as its metric's compute view has it; null for text.
     */
    private static String typeOf(EntityManifest m, EntityViewCompiler.Sources sources, String column) {
        if (m.fusedColumns().contains(column)) return EntityViewCompiler.fusedType(m, sources, column);
        for (EntityManifest.Join j : m.joins())
            for (Map.Entry<String, String> e : j.map().entrySet())
                if (e.getValue().equals(column)) return sources.typeOf(j.table(), e.getKey());
        return m.metricJoinOf(column)
            .map(j -> sources.metrics().get(j.metric()).types().get(j.measureOf(column))).orElse(null);
    }

    /**
     * Each formula's units, in declared order ({@link MetricUnits#checkStrict}): a formula another reads carries its
     * declared unit. The first refusal's text; empty when every formula holds.
     */
    static Optional<String> unitsBroken(EntityManifest m, Map<String, String> units, Set<String> unitless) {
        Map<String, String> known = new HashMap<>(units);
        m.formulas().forEach((name, f) -> known.put(name, f.unit()));
        for (Map.Entry<String, EntityManifest.Formula> e : m.formulas().entrySet()) {
            try {
                MetricUnits.checkStrict(e.getValue().expr(), e.getValue().unit(), known, unitless,
                    "formulas." + e.getKey());
            } catch (IllegalArgumentException refused) {
                return Optional.of(refused.getMessage());
            }
        }
        return Optional.empty();
    }

    /**
     * The joined measures' units, by their Entity column, as each metric's newest citation this tenant reads states
     * them: {@code units} for those with one, {@code unitless} for those it states without (a count); a measure cited
     * by none is in neither.
     */
    record OperandUnits(Map<String, String> units, Set<String> unitless) {}

    /** {@link OperandUnits} of {@code m}'s metric joins, each metric's citation read once. */
    static OperandUnits operandUnits(Connection c, long tenant, EntityManifest m) {
        Map<String, String> units = new HashMap<>();
        Set<String> unitless = new HashSet<>();
        for (EntityManifest.MetricJoin j : m.metricJoins())
            MetricStore.latestCitation(c, tenant, j.metric()).ifPresent(citation -> citation.cited(j.map().keySet())
                .forEach(measure -> {
                    String column = j.map().get(measure.column());
                    if (Text.present(measure.unit())) units.put(column, measure.unit());
                    else unitless.add(column);
                }));
        return new OperandUnits(units, unitless);
    }
}

package io.lumnik.hub.entity;

import io.lumnik.common.text.Text;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricUnits;
import io.lumnik.hub.metric.MetricValidator;
import io.lumnik.hub.unit.EntityUnits;
import io.lumnik.hub.unit.UnitWarnings;
import io.lumnik.hub.unit.UnitWarnings.JoinedMeasure;
import io.lumnik.hub.view.ColumnKind;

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
 *
 * <p>#2399: the Entity's durations ride the same SELECT, after the formulas: each a metric's closed duration
 * ({@link MetricCompiler#closedDurationSql}), its two dates typed as the view types them. A formula never reads one, nor
 * one a formula: each reads the columns the row holds.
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
    static String wrap(EntityManifest m, String body, EntityViewCompiler.Sources sources) {
        Map<String, String> done = new HashMap<>();
        StringBuilder select = new StringBuilder("SELECT f.*");
        for (String name : m.formulas().keySet()) {
            select.append(", ").append(sql(m, name, done)).append(" AS ").append(quoteIdent(name));
            if (select.length() > MetricCompiler.MAX_SQL)
                throw new FormulaRefusedException("formulas." + name
                    + ": the formulas up to this one expand past 64 KiB of SQL together; declare fewer formulas or "
                    + "reference fewer");
        }
        m.durations().forEach((name, d) -> select.append(", ").append(durationSql(m, sources, name, d)).append(" AS ")
            .append(quoteIdent(name)));
        return select.append("\nFROM (").append(body).append(") f").toString();
    }

    /** One duration's SQL (#2399): the metric's closed duration over its two dates, as the view types them. */
    private static String durationSql(EntityManifest m, EntityViewCompiler.Sources sources, String name,
                                      EntityManifest.Duration d) {
        String path = "durations." + name;
        return MetricCompiler.closedDurationSql(d.from(), dateType(m, sources, d.from(), path + ".from"), d.to(),
            dateType(m, sources, d.to(), path + ".to"), m.sqlZone());
    }

    /**
     * The type the view gives {@code column}, a duration's date: a date or a timestamp, else refused at {@code path} as a
     * metric refuses it.
     */
    private static String dateType(EntityManifest m, EntityViewCompiler.Sources sources, String column, String path) {
        String type = EntityViewCompiler.rowColumnType(m, sources, column);
        if (!ColumnKind.ofType(type).temporal())
            throw new FormulaRefusedException(path + ": " + column + " is a " + (type == null ? "text" : type)
                + " column; a duration needs a date or a timestamp");
        return type;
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
     * from their metrics' citations. Before them, each duration's two dates a date or a timestamp (#2399).
     */
    static void preflight(Connection c, long tenant, EntityManifest m, EntityViewCompiler.Sources sources) {
        m.durations().forEach((name, d) -> durationSql(m, sources, name, d));   // #2399: two dates, before any change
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
        unitsBroken(c, tenant, m, sources.vocabulary()).ifPresent(why -> {
            throw new FormulaRefusedException(why);
        });
    }

    /**
     * Whether {@code m}'s formulas hold their units, each joined measure's read from its metric's newest citation: the
     * first refusal's text, empty when every formula holds (or it has none). A joined metric's re-apply asks it after
     * compiling on its transaction (#2300): the newest citation is then the one it is about to commit.
     */
    public static Optional<String> unitsBroken(Connection c, long tenant, EntityManifest m) {
        return m.formulas().isEmpty() ? Optional.empty() : unitsBroken(c, tenant, m, EntityUnits.vocabulary(c, m));
    }

    /** {@link #unitsBroken(Connection, long, EntityManifest)} in {@code vocabulary}, the Entity's owner's (#2541). */
    private static Optional<String> unitsBroken(Connection c, long tenant, EntityManifest m, Vocabulary vocabulary) {
        if (m.formulas().isEmpty()) return Optional.empty();
        OperandUnits cited = operandUnits(c, tenant, m);
        return unitsBroken(m, cited.units(), cited.unitless(), vocabulary);
    }

    /**
     * The type the view gives a column a formula reads: a column the row holds as {@link EntityViewCompiler#rowColumnType}
     * says, a joined measure's as its metric's compute view has it; null for text.
     */
    static String typeOf(EntityManifest m, EntityViewCompiler.Sources sources, String column) {
        if (m.canonicalColumns().contains(column)) return EntityViewCompiler.rowColumnType(m, sources, column);
        return m.metricJoinOf(column)
            .map(j -> sources.metrics().get(j.metric()).types().get(j.measureOf(column))).orElse(null);
    }

    /**
     * Each formula's units, in declared order ({@link MetricUnits#checkStrict}): a formula another reads carries its
     * declared unit. The first refusal's text; empty when every formula holds.
     */
    static Optional<String> unitsBroken(EntityManifest m, Map<String, String> units, Set<String> unitless,
                                        Vocabulary vocabulary) {
        Map<String, String> known = new HashMap<>(units);
        m.formulas().forEach((name, f) -> known.put(name, f.unit()));
        for (Map.Entry<String, EntityManifest.Formula> e : m.formulas().entrySet()) {
            try {
                MetricUnits.checkStrict(e.getValue().expr(), e.getValue().unit(), known, unitless,
                    "formulas." + e.getKey(), vocabulary);
            } catch (IllegalArgumentException refused) {
                return Optional.of(refused.getMessage());
            }
        }
        return Optional.empty();
    }

    /**
     * The joined measures' units, by their Entity column, as each metric's newest citation this tenant reads states
     * them: {@code units} for those with one, {@code unitless} for those it states without (a count); a measure cited
     * by none is in neither. #2436: with them, the columns the row holds whose {@code unit} is a text.
     */
    record OperandUnits(Map<String, String> units, Set<String> unitless) {}

    /** {@link OperandUnits} of {@code m}'s metric joins, each metric's citation read once, and of its row's columns. */
    static OperandUnits operandUnits(Connection c, long tenant, EntityManifest m) {
        Map<String, String> units = new HashMap<>();
        Set<String> unitless = new HashSet<>();
        // #2436: a column the row holds carries the unit its columns.<name>.unit writes; one read per row is unknown here
        Set<String> row = new HashSet<>(m.canonicalColumns());
        m.columns().forEach((column, meta) -> {
            if (meta != null && row.contains(column) && Text.present(meta.unit()) && meta.unitColumn() == null)
                units.put(column, meta.unit());
        });
        for (JoinedMeasure j : UnitWarnings.joinedMeasures(m, metric -> MetricStore.latestCitation(c, tenant, metric)))
            if (j.unit() != null) units.put(j.column(), j.unit());
            else unitless.add(j.column());
        return new OperandUnits(units, unitless);
    }
}

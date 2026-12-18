package io.lumnik.hub.unit;

import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.extraction.spi.ask.MetricCitation.CitedMeasure;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.PeriodColumns;
import io.lumnik.hub.metric.StoredCitation;

import java.sql.Connection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * #2523: what a read's columns hold, for the display to show ({@link DisplayUnits}): the unit each column is stored in,
 * as written and in the read's order; the columns that hold readings, the only ones a unit with an offset moves; and the
 * columns that never move — a periods entry's window, its days, its bounds, its coverage, a metric's own or joined by an
 * Entity: the window's length and edges, no figure. Read now, as the figures are: a metric's citation, an Entity's units.
 * {@code owner}: its source's, whose units {@code declared} is written in — none for a shared source, which reads the
 * catalogue only (#2542): what the display converts from, read when it moves a figure ({@link UnitsStore#vocabulary}).
 */
public record ReadUnits(Map<String, String> declared, Set<String> levels, Set<String> still, Long owner) {

    /** A read whose columns hold no unit: a table neither an Entity's nor a metric's. */
    public static final ReadUnits NONE = new ReadUnits(Map.of(), Set.of(), Set.of(), null);

    /** A level: the average, the least or the most of one column, filtered or not — never of an expression over columns. */
    private static final Pattern LEVEL = Pattern.compile("(avg|min|max)\\([A-Za-z_][A-Za-z0-9_]*\\)(\\s.*)?");

    /**
     * An Entity's columns, in its view's order, as {@link EntityUnits} reads them — a column joined from a metric in its
     * measure's unit — each metric's citation read once. A canonical column holds the row's readings; a metric's value, a
     * formula, a duration or a span is computed. A column joined from a window's days, bounds or coverage never moves.
     */
    public static ReadUnits of(Connection c, long tenant, EntityManifest m) {
        Map<String, Optional<StoredCitation>> citations = new HashMap<>();
        Function<String, Optional<StoredCitation>> citationOf =
            metric -> citations.computeIfAbsent(metric, name -> MetricStore.latestCitation(c, tenant, name));
        // what each is written as, whatever reads it
        Map<String, UnitRef> units = UnitWarnings.unitsOf(m, citationOf, Vocabulary.CATALOGUE);
        Map<String, String> declared = new LinkedHashMap<>();
        for (String column : m.viewColumns())
            if (units.get(column) != null) declared.put(column, units.get(column).written());
        Set<String> still = new HashSet<>();
        for (EntityManifest.MetricJoin join : m.metricJoins())
            citationOf.apply(join.metric()).map(ReadUnits::window).ifPresent(window -> join.map().forEach(
                (measure, column) -> { if (window.contains(measure)) still.add(column); }));
        return new ReadUnits(declared, Set.copyOf(m.canonicalColumns()), still, EntityViewCompiler.owner(c, m.name()));
    }

    /**
     * A metric's {@code columns}, in their order, as {@code citation} states them — written in its {@code owner}'s
     * units; a level is a measure averaging, or taking the least or the most of, one column.
     */
    public static ReadUnits of(StoredCitation citation, List<String> columns, Long owner) {
        Set<String> levels = new HashSet<>();
        for (StoredCitation.Measure m : citation.measures())
            if (m.expression() != null && LEVEL.matcher(m.expression()).matches()) levels.add(m.column());
        Map<String, String> cited = new HashMap<>();
        for (CitedMeasure c : citation.cited(columns)) cited.put(c.column(), c.unit());
        Map<String, String> declared = new LinkedHashMap<>();
        for (String column : columns)
            if (cited.containsKey(column)) declared.put(column, cited.get(column));
        return new ReadUnits(declared, levels, window(citation), owner);
    }

    /** The units of the columns the display may move: every one declared but those that never move. */
    public Map<String, String> moving() {
        Map<String, String> moving = new LinkedHashMap<>(declared);
        moving.keySet().removeAll(still);
        return moving;
    }

    /** These, of {@code columns} only, in their order. */
    public ReadUnits only(List<String> columns) {
        Map<String, String> kept = new LinkedHashMap<>();
        for (String column : columns)
            if (declared.containsKey(column)) kept.put(column, declared.get(column));
        return new ReadUnits(kept, levels, still, owner);
    }

    /** {@code citation}'s periods windows: each entry's days, bounds and coverage. */
    private static Set<String> window(StoredCitation citation) {
        Set<String> window = new HashSet<>();
        for (StoredCitation.PeriodsEntry entry : citation.periods())
            for (StoredCitation.PeriodsColumn c : entry.columns())
                if (c.role() == PeriodColumns.Role.DAYS || c.role() == PeriodColumns.Role.BOUND
                    || c.role() == PeriodColumns.Role.COVERAGE) window.add(c.column());
        return window;
    }
}

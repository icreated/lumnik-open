package io.lumnik.hub.ask;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.text.Text;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.metric.AcrossColumns;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricStore.ListedMetric;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.OverTimeColumns;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Discovery source for declared metrics (#2150). For a scope, one {@link SchemaCard.Table} per valid metric the tenant
 * reads, pointing at {@code connector.metric_<name>}: the chat then reads the declared number instead of writing its
 * own aggregate. Each measure is a column named after itself, described by its meaning and unit; the filter is never
 * on the card (a model that sees it copies it onto the raw table), nor is {@code _disputed}. The columns and their
 * types are the compiled view's own, the measures' words the stored citation of the row's current version (title, description, grain, measures); no YAML is read.
 * A metric whose citation says it has no groups is marked {@link SchemaCard.Table#oneRow}, for {@link ReaggregationGuard}.
 */
@ApplicationScoped
public class MetricSchemaBuilder {

    private static final Logger LOG = Logger.getLogger(MetricSchemaBuilder.class);

    @Inject MetricStore store;
    @Inject EntityRegistry entities;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    /** What {@link #entry} says of a metric's period: {@code month of order_date (Europe/Paris)}. */
    private static final Pattern PERIOD = Pattern.compile("\\w+ of \\S+ \\(\\S+\\)");

    /** Whether {@code column}, of a metric's table, is its period, each value the start of one: its name alone does not say so. */
    static boolean isPeriod(SchemaCard.Column column) {
        return column.description() != null && PERIOD.matcher(column.description()).matches() && column.description().startsWith(column.name() + " of ");
    }

    /**
     * The valid metrics of this scope this tenant owns or shares in, as card tables; a blank or padded scope has none.
     * Two reads for the whole scope: the metrics with their current citations, then every view's column types in one
     * catalogue query. A metric whose own entry cannot be built (its citation does not read, its entity cannot be found)
     * is left off, never failing the card: the rest of the scope's card is still built and saved, and the Ask cannot
     * read a metric its card does not list.
     */
    public List<SchemaCard.Table> resolve(long tenantId, String scope) {
        if (Text.blank(scope) || !scope.equals(scope.strip())) return List.of();
        List<ListedMetric> valid = store.list(tenantId, Optional.of(Set.of(scope))).stream()
            .filter(l -> "valid".equals(l.metric().status())).toList();
        if (valid.isEmpty()) return List.of();
        Map<String, Map<String, String>> types = viewTypes(valid.stream().map(l -> l.metric().name()).toList());
        List<SchemaCard.Table> tables = new ArrayList<>();
        for (ListedMetric listed : valid) {
            StoredMetric m = listed.metric();
            Map<String, String> columns = types.getOrDefault(m.name(), Map.of());
            // a metric deleted or re-applied since the list has no view or definition to describe: not on this card
            if (columns.isEmpty() || listed.citation() == null) continue;
            try {
                tables.add(entry(m.name(), listed.title(), columns, listed.citation(), entityOf(tenantId, m.entity())));
            } catch (RuntimeException e) {
                LOG.warn("metric " + m.name() + " left off the card of scope " + scope + ": its entry cannot be built", e);
            }
        }
        return tables;
    }

    /** The name a metric's view carries on a card: {@code connector.metric_<name>}, unquoted. */
    public static String cardTableName(String metric) {
        return MetricCompiler.VIEW_PREFIX + metric;
    }

    /** Per metric, its compiled view's column types in the view's order, in one catalogue query; none when not compiled. */
    Map<String, Map<String, String>> viewTypes(List<String> metrics) {
        Map<String, String> metricOf = new HashMap<>();
        for (String metric : metrics) metricOf.put(MetricCompiler.viewName(metric), metric);
        Map<String, Map<String, String>> types = new HashMap<>();
        Jdbc.query(adminDs, "MetricSchemaBuilder.viewTypes", "SELECT v.relation, a.attname, "
            + "pg_catalog.format_type(a.atttypid, a.atttypmod) FROM unnest(?::text[]) AS v(relation) "
            + "JOIN pg_catalog.pg_attribute a ON a.attrelid = pg_catalog.to_regclass(v.relation) "
            + "WHERE a.attnum > 0 AND NOT a.attisdropped ORDER BY v.relation, a.attnum",
            ps -> ps.setArray(1, ps.getConnection().createArrayOf("text", metricOf.keySet().toArray())),
            rs -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)})
            .forEach(r -> types.computeIfAbsent(metricOf.get(r[0]), k -> new LinkedHashMap<>()).put(r[1], r[2]));
        return types;
    }

    EntityManifest entityOf(long tenantId, String entity) {
        return entities.find(tenantId, entity);
    }

    /**
     * A measure's words on a card: its expression, then its unit, then {@code ; <name> = <rule>} for each duration it
     * reads (#2330), as {@code citation} states it — what {@link TotalForRowsGuard} reads, on a metric's entry and on
     * an Entity's column joined from it (#2288).
     */
    static String words(StoredCitation citation, StoredCitation.Measure measure) {
        String words = Text.present(measure.unit()) ? measure.expression() + " (" + measure.unit() + ")"
            : measure.expression();
        return words + citation.durationClauses(measure.durations());
    }

    /**
     * One entry. {@code viewTypes} is the compiled view's columns in order (dimensions, grain, measures,
     * {@code _disputed}); the measures are those the citation names, listed first, then every across column (#2161)
     * in citation order, kept apart from the measures (#2187), then every over_time column (#2248) and every periods
     * column (#2304), listed with them: a value per group of the metric's own, read as it is; every other column a
     * dimension. An entry's formula is also {@link SchemaCard.Table#composed}: never added nor averaged over rows.
     */
    static SchemaCard.Table entry(String name, String title, Map<String, String> viewTypes, String citationJson,
                                  EntityManifest entity) {
        StoredCitation citation = StoredCitation.parse(name, citationJson);
        StoredCitation.Grain grain = citation.grain();
        Set<String> measureNames = new LinkedHashSet<>();
        for (StoredCitation.Measure measure : citation.measures()) measureNames.add(measure.column());
        // An across, over_time or periods column is listed after the measures: none is a dimension.
        Set<String> acrossNames = new LinkedHashSet<>(citation.acrossColumns());
        acrossNames.addAll(citation.overTimeColumns());
        acrossNames.addAll(citation.periodsColumns());

        List<SchemaCard.Column> dimensions = new ArrayList<>();
        viewTypes.forEach((column, type) -> {
            if (MetricCompiler.DISPUTED_COLUMN.equals(column) || measureNames.contains(column)
                || acrossNames.contains(column)) return;
            if (grain != null && column.equals(grain.unit())) {
                dimensions.add(new SchemaCard.Column(column, type, column, grain.unit() + " of " + grain.column()
                    + " (" + grain.zone() + ")", null, List.of()));
                return;
            }
            EntityManifest.ColumnMeta meta = entity == null ? null : entity.columns().get(column);
            dimensions.add(new SchemaCard.Column(column, type, column, meta == null ? null : meta.description(), null,
                List.of()));
        });
        List<SchemaCard.Column> columns = new ArrayList<>(dimensions);
        for (StoredCitation.Measure measure : citation.measures()) {
            String column = measure.column();
            columns.add(new SchemaCard.Column(column, viewTypes.getOrDefault(column, "numeric"), column,
                words(citation, measure), null, List.of(), measure.unit()));
        }
        List<SchemaCard.Distribution> distributions = new ArrayList<>();
        for (StoredCitation.AcrossEntry across : citation.across()) acrossColumns(across, viewTypes, columns, distributions);
        for (StoredCitation.OverTimeEntry series : citation.overTime()) overTimeColumns(series, viewTypes, columns);
        List<SchemaCard.Composed> composed = new ArrayList<>();
        for (StoredCitation.PeriodsEntry entry : citation.periods())
            periodsColumns(name, entry, viewTypes, columns, composed);
        StringBuilder text = new StringBuilder();
        if (Text.present(citation.description())) text.append(citation.description());
        text.append(" — declared metric, already aggregated, one row");
        if (!dimensions.isEmpty())
            text.append(" per ").append(String.join(", ", dimensions.stream().map(SchemaCard.Column::name).toList()));
        return new SchemaCard.Table(cardTableName(name), Text.present(title) ? title : name, columns,
            text.toString().strip(), List.of(), Boolean.FALSE.equals(citation.grouped()), List.copyOf(measureNames),
            distributions, List.copyOf(acrossNames), List.of(), composed, List.of(),
            Boolean.TRUE.equals(citation.grouped()) ? dimensions.stream().map(SchemaCard.Column::name).toList() : List.of());
    }

    /**
     * One periods entry's columns (#2304), appended to {@code columns}, as over_time's are: the first reads the entry's
     * rule then its meaning, the others their meaning, a unit last. A formula reads its own definition, said computed
     * for each group and never added nor averaged over groups ({@link AskSentences#GROUP_FORMULA}); it is
     * {@code composed} from this metric ({@link JoinedSumGuard} refuses a sum of it). The rule, never a bound: the
     * bounds are each row's.
     */
    private static void periodsColumns(String metric, StoredCitation.PeriodsEntry entry, Map<String, String> viewTypes,
                                       List<SchemaCard.Column> columns, List<SchemaCard.Composed> composed) {
        for (int i = 0; i < entry.columns().size(); i++) {
            StoredCitation.PeriodsColumn c = entry.columns().get(i);
            StoredCitation.PeriodsFormula formula = entry.formula(c.column());
            String words = formula != null ? formula.definition()
                : StoredCitation.CitedColumn.words(i == 0 ? entry.definition() : null, c.meaning());
            if (words != null && Text.present(c.unit())) words += " (" + c.unit() + ")";
            if (formula != null) {
                composed.add(new SchemaCard.Composed(c.column(), words, List.of(metric), null));
                words += AskSentences.GROUP_FORMULA;
            }
            columns.add(new SchemaCard.Column(c.column(), viewTypes.getOrDefault(c.column(), "numeric"), c.column(),
                words, null, List.of(), c.unit()));
        }
    }

    /**
     * One over_time entry's columns, appended to {@code columns}: the first reads the entry's rule then its meaning,
     * the others their meaning, a column in the measure's unit that unit last. A preset's class (#2249) is text, its
     * labels the values it allows. The rule, never the coverage instant: that is each row's.
     */
    private static void overTimeColumns(StoredCitation.OverTimeEntry series, Map<String, String> viewTypes,
                                        List<SchemaCard.Column> columns) {
        for (int i = 0; i < series.columns().size(); i++) {
            StoredCitation.SeriesColumn c = series.columns().get(i);
            boolean isClass = c.role() == OverTimeColumns.Role.CLASS;
            String words = StoredCitation.CitedColumn.words(i == 0 ? series.definition() : null, c.meaning());
            if (words != null && Text.present(c.unit())) words += " (" + c.unit() + ")";
            columns.add(new SchemaCard.Column(c.column(), viewTypes.getOrDefault(c.column(), isClass ? "text" : "numeric"),
                c.column(), words, null, isClass ? series.labels() : List.of(), c.unit()));
        }
    }

    /**
     * One across entry's columns, appended to {@code columns}; its distribution, when it has a class label, to
     * {@code distributions}. The first column reads the entry's definition then its meaning, a companion its meaning
     * only, a unit last; a class label also carries its labels as the domain and how to read the class sizes.
     */
    private static void acrossColumns(StoredCitation.AcrossEntry across, Map<String, String> viewTypes,
                                      List<SchemaCard.Column> columns, List<SchemaCard.Distribution> distributions) {
        StoredCitation.CitedColumn label = across.columns().stream()
            .filter(c -> c.role() == AcrossColumns.Role.LABEL).findFirst().orElse(null);
        boolean classes = label != null && !across.labels().isEmpty();
        SchemaCard.Distribution distribution = null;
        if (classes) {
            List<String> read = new ArrayList<>();
            for (StoredCitation.CitedColumn c : across.columns())
                if (c.role() != null && c.role().inDistribution()) read.add(c.column());
            distribution = new SchemaCard.Distribution(label.column(), across.within(), read);
            distributions.add(distribution);
        }
        for (int i = 0; i < across.columns().size(); i++) {
            StoredCitation.CitedColumn c = across.columns().get(i);
            String words = c.words(i == 0 ? across.definition() : null);
            if (words != null && Text.present(c.unit())) words += " (" + c.unit() + ")";
            List<String> allowed = List.of();
            if (distribution != null && c == label) {
                allowed = across.labels();
                String reading = reading(distribution.readColumns(),
                    across.carriesClassShare() ? null : across.measure());
                words = words == null ? reading : (words.endsWith(".") ? words : words + ".") + " " + reading;
            }
            columns.add(new SchemaCard.Column(c.column(), viewTypes.getOrDefault(c.column(),
                c.role() == AcrossColumns.Role.LABEL ? "text" : "numeric"), c.column(), words, null, allowed, c.unit()));
        }
    }

    /**
     * How to read a class distribution: the class sizes and shares repeat on every row. Showing the class beside a class
     * filter's rows is the SQL prompt's class-filter line: said here, it never moved the 7B (#2161). A cut over a
     * measure that does not add up ({@code unshared}, null otherwise) has no value share, and its reading says so: told
     * nothing, the 7B gave the count share as the value's (#2392).
     */
    private static String reading(List<String> cols, String unshared) {
        String read = SqlIdentifiers.quoteIdents(cols) + ", never with count(*).";
        if (unshared == null)
            return "The class sizes and value shares are columns of every row: read them with SELECT DISTINCT " + read;
        return "The class sizes are columns of every row: read them with SELECT DISTINCT " + read
            + " No column holds a class's share of the value: " + unshared
            + " does not add up, so a class carries no share of it.";
    }
}

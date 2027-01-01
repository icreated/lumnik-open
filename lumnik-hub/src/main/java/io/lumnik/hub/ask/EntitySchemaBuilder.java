package io.lumnik.hub.ask;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.text.Text;
import io.lumnik.extraction.spi.ask.MetricCitation.CitedMeasure;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.entity.EntityFormulaCitation;
import io.lumnik.hub.entity.resolution.EntityResolutionState;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.PeriodColumns;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.tenant.ManifestOwner;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Discovery source for fused ENTITY views. Entities live in connector.entity_manifest (global,
 * not per-connector) and declare which scopes can see them. For a scope, emit one
 * SchemaCard.Table per matching entity, pointing at its connector.v_&lt;name&gt; view with the
 * manifest's canonical columns. The columns come from the manifest, their types from the compiled view.
 */
@ApplicationScoped
public class EntitySchemaBuilder {

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    @Inject EntityManifestParser parser;

    /**
     * Entity views visible in this scope to this tenant, as SchemaCard tables (connector.v_&lt;name&gt; + canonical
     * cols): another tenant's Entity is not on its card (#2050).
     */
    public List<SchemaCard.Table> resolve(long tenantId, String scope) {
        String sql = "SELECT name, yaml_text FROM connector.entity_manifest "
            + "WHERE scopes && ARRAY[?]::text[] AND " + ManifestOwner.READS + " ORDER BY name";
        try (Connection cx = adminDs.getConnection()) {
            return Jdbc.query(cx, "EntitySchemaBuilder.resolve", sql, ps -> {
                ps.setString(1, scope);
                ps.setLong(2, tenantId);
            }, rs -> {
                String name = rs.getString("name"); // stored lower-cased
                EntityManifest m;
                try {
                    m = parser.parse(rs.getString("yaml_text"));
                } catch (RuntimeException e) {
                    throw new IllegalStateException(
                        "EntitySchemaBuilder.resolve: stored manifest " + name + " does not parse", e);
                }
                // The compiled view's own types (#1325): a date the sources agree on is a date here,
                // so a view filters it and Ask writes SQL for it as on a table. Text before compiling.
                Map<String, String> types = EntityViewCompiler.viewColumnTypes(cx, name);
                List<SchemaCard.Column> cols = new ArrayList<>();
                for (String c : m.canonicalColumns())
                    cols.add(column(c, m.columns().get(c), types.getOrDefault(c, "text")));
                Map<String, StoredCitation> byMetric = citations(cx, tenantId, m);
                List<SchemaCard.Joined> joined = joinedColumns(m, byMetric, types, cols);
                List<SchemaCard.Composed> composed = formulaColumns(m, byMetric, types, cols);
                List<SchemaCard.Duration> durations = durationColumns(m, types, cols);
                if (m.resolution() != null) {
                    addResolutionColumns(cols);
                }
                // The table's LABEL is the entity's `label:` when it declares one, and its
                // name otherwise — the same ladder the per-column label above walks. A
                // kind:View with no `title:` falls back to exactly this, so before the
                // manifest could carry one the ladder's every rung was the technical name
                // and a generated view was headed `acmecustomer` (#501).
                return new SchemaCard.Table(cardTableName(name), or(m.label(), name), cols, m.description(),
                    usablePoints(m, types), false, List.of(), List.of(), List.of(), joined, composed, durations,
                    m.match());
            });
        } catch (SQLException e) {
            throw new RuntimeException(Jdbc.failureText("EntitySchemaBuilder.resolve", e), e);
        }
    }

    /** A canonical column of the card: its label, its grounding and, #2509, the unit its Entity declares. */
    static SchemaCard.Column column(String name, EntityManifest.ColumnMeta meta, String type) {
        if (meta == null) return new SchemaCard.Column(name, type, name);
        return new SchemaCard.Column(name, type, or(meta.label(), name), meta.description(), meta.example(),
            meta.values(), meta.unit());
    }

    /**
     * The citation of each metric {@code m} joins, of its newest definition this tenant reads; a metric it reads none of
     * is not in it, and leaves its columns off the card.
     */
    private static Map<String, StoredCitation> citations(Connection cx, long tenantId, EntityManifest m) {
        Map<String, StoredCitation> byMetric = new HashMap<>();
        for (String metric : m.metricJoins().stream().map(EntityManifest.MetricJoin::metric).distinct().toList())
            MetricStore.latestCitation(cx, tenantId, metric).ifPresent(citation -> byMetric.put(metric, citation));
        return byMetric;
    }

    /**
     * #2288: the columns an Entity joins from metrics, added to {@code cols} as the view types them, each described by its
     * metric's definition — the figure of the row's group, the same on each of its rows — and where each comes from, as
     * a metric's card entry words its measure: what a guard reads by origin ({@link TotalForRowsGuard}). Only the
     * metrics of {@code byMetric}.
     */
    static List<SchemaCard.Joined> joinedColumns(EntityManifest m, Map<String, StoredCitation> byMetric,
                                                         Map<String, String> types, List<SchemaCard.Column> cols) {
        List<SchemaCard.Joined> joined = new ArrayList<>();
        for (EntityManifest.MetricJoin j : m.metricJoins()) {
            StoredCitation citation = byMetric.get(j.metric());
            if (citation == null) continue;
            String title = or(citation.title(), j.metric());
            List<String> keys = List.copyOf(j.on().keySet());
            boolean rowPerGroup = rowPerGroup(m, j);
            List<String> on = List.copyOf(j.on().values());
            Map<String, CitedMeasure> cited = new HashMap<>();
            for (CitedMeasure c : citation.cited(j.map().keySet())) cited.put(c.column(), c);
            j.map().forEach((measure, column) -> {
                CitedMeasure c = cited.get(measure);
                String suffix = c != null && Text.present(c.unit()) ? " (" + c.unit() + ")" : "";
                // a measure's words as its metric's card entry writes them; an across or over_time column's definition
                String words = citation.measures().stream().filter(x -> x.column().equals(measure)).findFirst()
                    .or(() -> windowSide(citation, measure)).map(x -> MetricSchemaBuilder.words(citation, x))
                    .orElse(c == null ? null : c.definition() + suffix);
                cols.add(new SchemaCard.Column(column, types.getOrDefault(column, "numeric"), column, title + ", by "
                    + String.join(", ", keys) + ": " + (c == null ? measure : c.definition()) + suffix
                    + " — the figure of the row's group, the same on each of its rows, not the row's own", null, List.of(),
                    c == null ? null : c.unit()));
                joined.add(new SchemaCard.Joined(column, j.metric(), title, keys, on, words, rowPerGroup));
            });
        }
        return joined;
    }

    /**
     * #2304: the measure a column of a window reads, when it is one of its sides — the measure over the current or the
     * previous window, a total of the same rows, read as the measure is by what a guard reads by origin; empty for any
     * other column of a window, and for a column of none.
     */
    private static Optional<StoredCitation.Measure> windowSide(StoredCitation citation, String column) {
        return citation.periodsEntryOf(column).flatMap(entry -> entry.columns().stream()
            .filter(x -> x.column().equals(column) && x.of() != null
                && (x.role() == PeriodColumns.Role.CURRENT || x.role() == PeriodColumns.Role.PREVIOUS))
            .findFirst()).flatMap(side -> citation.measures().stream().filter(x -> x.column().equals(side.of()))
            .findFirst());
    }

    /**
     * #2300: the formulas {@code m} declares, added to {@code cols} as the view types them, each described as the figure
     * its Entity declares — as written, its unit right after it, then each column it reads unfolded down to the metrics —
     * computed on each row, never added nor averaged over rows; and the metrics it is composed from, transitively, whose
     * results the figure waits for ({@link AskToSqlAgent#joinedMetricsRead}). Computed on each row, never said to be the
     * row's own: an operand joined from a metric may be its group's figure, the same on each of its rows. The chat reads
     * it, never recomputes it. A formula over a metric off {@code byMetric} is off the card, as that metric's columns are.
     */
    static List<SchemaCard.Composed> formulaColumns(EntityManifest m, Map<String, StoredCitation> byMetric,
                                                     Map<String, String> types, List<SchemaCard.Column> cols) {
        List<SchemaCard.Composed> composed = new ArrayList<>();
        for (String column : m.formulaColumns()) {
            List<String> metrics = m.withFormulaOperands(List.of(column)).stream().map(m::metricOf)
                .flatMap(Optional::stream).distinct().toList();
            if (!byMetric.keySet().containsAll(metrics)) continue;
            String words = EntityFormulaCitation.definitionWithUnit(m, column, byMetric);
            cols.add(new SchemaCard.Column(column, types.getOrDefault(column, "numeric"), column, "a figure declared on "
                + m.name() + ": " + words + AskSentences.ROW_FORMULA, null, List.of(),
                m.formulaOf(column).map(EntityManifest.Formula::unit).orElse(null)));
            String written = m.formulaOf(column).map(EntityManifest.Formula::formula).orElse(null);
            composed.add(new SchemaCard.Composed(column, words, metrics, written));
        }
        return composed;
    }

    /**
     * #2399: the durations {@code m} declares, added to {@code cols} as columns of the row, as the view types them
     * (whole days, {@code integer}), labelled and described as the integrator grounds them, then the duration's rule in a
     * metric's words ({@link MetricCompiler#closedDurationRule}). Nothing forbids adding or averaging one over rows: it is
     * the row's own number, computed from two dates it holds. Each is returned too, for the guard that refuses counting
     * its days again from its two dates ({@link DeclaredFormulaGuard}).
     */
    static List<SchemaCard.Duration> durationColumns(EntityManifest m, Map<String, String> types,
                                                     List<SchemaCard.Column> cols) {
        List<SchemaCard.Duration> durations = new ArrayList<>();
        m.durations().forEach((name, d) -> {
            durations.add(new SchemaCard.Duration(name, d.from(), d.to()));
            EntityManifest.ColumnMeta meta = m.columns().get(name);
            String rule = "a duration declared on " + m.name() + ": "
                + MetricCompiler.closedDurationRule(d.from(), d.to(), m.sqlZone()) + " — a whole number of days on each row";
            String description = meta != null && Text.present(meta.description()) ? meta.description() + " — " + rule
                : rule;
            cols.add(new SchemaCard.Column(name, types.getOrDefault(name, "integer"), or(meta == null ? null
                : meta.label(), name), description, meta == null ? null : meta.example(),
                meta == null ? List.of() : meta.values(), meta == null ? null : meta.unit()));
        });
        return durations;
    }

    /**
     * Whether each row of {@code m} is a group of {@code j}'s metric: the join meets the whole match key. Never for an
     * Entity that declares none (a {@code resolution:}): its rows are resolved, not matched on a key.
     */
    static boolean rowPerGroup(EntityManifest m, EntityManifest.MetricJoin j) {
        return m.match() != null && !m.match().isEmpty() && j.on().values().containsAll(m.match());
    }

    /**
     * #1974: the points whose two columns are numbers in the compiled view now. A run that retyped one to text leaves
     * the entity standing; its point is simply not offered to the model any more.
     */
    static List<SchemaCard.Point> usablePoints(EntityManifest m, Map<String, String> types) {
        return m.points().stream()
            .filter(p -> EntityViewCompiler.isNumber(types.get(p.lat())) && EntityViewCompiler.isNumber(types.get(p.lon())))
            .map(p -> new SchemaCard.Point(p.name(), p.lat(), p.lon()))
            .toList();
    }

    /** The name an entity's view carries on a card: {@code connector.v_<name>}, unquoted. */
    public static String cardTableName(String entityName) {
        return "connector.v_" + entityName.toLowerCase(Locale.ROOT);
    }

    /**
     * The declared display name, or the technical one — the ladder both a column's {@code label:}
     * and an entity's own walk. A blank is an absent label, not an empty one: YAML's {@code label:}
     * with nothing after it must not make a card whose heading is a space.
     */
    private static String or(String label, String fallback) {
        return (Text.present(label)) ? label : fallback;
    }

    /**
     * {@code _entity_id}/{@code _resolution} (#622) — {@link
     * io.lumnik.hub.entity.EntityViewCompiler#appendResolvedSourceBranch} already computes both on
     * the compiled view for every resolution-bearing entity, via a LEFT JOIN so an unresolved row
     * is never dropped; only a card declaration was missing. Unlike {@code _conflicts} (a jsonb
     * blob kept off the card on purpose — see {@code AbstentionGuard}), {@code _resolution} is a
     * plain scalar enum, safe to declare with a domain so the model can honestly answer "how many
     * could not be resolved" by grouping on a real, declared fact instead of inventing one.
     *
     * <p>The domain deliberately does NOT list {@code null} as an allowed value — {@code
     * DomainGuard} checks literal filters, and {@code NULL} is never a literal one writes on the
     * right of {@code =}. The caveat instead lives in the description text, where a model reads it
     * before deciding how to phrase a count: the LEFT JOIN means a row with no resolution pass yet
     * carries {@code _resolution IS NULL}, not one of the states — a query that only branches
     * on those would silently omit exactly the rows the "how many were not resolved" question
     * is asking about.
     */
    private static void addResolutionColumns(List<SchemaCard.Column> cols) {
        cols.add(new SchemaCard.Column("_entity_id", "uuid", "Resolved entity",
            "The canonical entity this row resolved to. NULL before the first resolution pass, "
                + "or whenever _resolution is not 'resolved'.",
            null, List.of()));
        cols.add(new SchemaCard.Column("_resolution", "text", "Resolution state",
            "How this row's identity resolution currently stands. NULL means no resolution pass "
                + "has processed this row yet — treat NULL together with the non-resolved states "
                + "when counting rows that are not resolved, or the count will silently omit rows "
                + "still waiting for a pass.",
            "resolved", Arrays.stream(EntityResolutionState.values()).map(EntityResolutionState::sqlValue).toList()));
    }
}

package io.lumnik.hub.ask;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.text.Text;
import io.lumnik.extraction.spi.ask.MetricCitation.CitedMeasure;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.tenant.ManifestOwner;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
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
                for (String c : m.canonicalColumns()) {
                    EntityManifest.ColumnMeta meta = m.columns().get(c);
                    String type = types.getOrDefault(c, "text");
                    if (meta == null) {
                        cols.add(new SchemaCard.Column(c, type, c));
                    } else {
                        cols.add(new SchemaCard.Column(c, type, or(meta.label(), c),
                            meta.description(), meta.example(), meta.values()));
                    }
                }
                List<SchemaCard.Joined> joined = joinedColumns(cx, tenantId, m, types, cols);
                if (m.resolution() != null) {
                    addResolutionColumns(cols);
                }
                // The table's LABEL is the entity's `label:` when it declares one, and its
                // name otherwise — the same ladder the per-column label above walks. A
                // kind:View with no `title:` falls back to exactly this, so before the
                // manifest could carry one the ladder's every rung was the technical name
                // and a generated view was headed `acmecustomer` (#501).
                return new SchemaCard.Table(cardTableName(name), or(m.label(), name), cols, m.description(),
                    usablePoints(m, types), false, List.of(), List.of(), List.of(), joined);
            });
        } catch (SQLException e) {
            throw new RuntimeException(Jdbc.failureText("EntitySchemaBuilder.resolve", e), e);
        }
    }

    /**
     * #2288: the columns an Entity joins from metrics, added to {@code cols} as the view types them, each described by its
     * metric's definition — the figure of the row's group, the same on each of its rows — and where each comes from, as
     * a metric's card entry words its measure: what a guard reads by origin ({@link TotalForRowsGuard}). The metric's
     * newest definition this tenant reads; a metric it reads none of leaves its columns off the card.
     */
    private static List<SchemaCard.Joined> joinedColumns(Connection cx, long tenantId, EntityManifest m,
                                                         Map<String, String> types, List<SchemaCard.Column> cols) {
        List<SchemaCard.Joined> joined = new ArrayList<>();
        for (EntityManifest.MetricJoin j : m.metricJoins()) {
            Optional<MetricStore.Definition> definition = MetricStore.latestDefinition(cx, tenantId, j.metric());
            if (definition.isEmpty()) continue;
            StoredCitation citation = StoredCitation.parse(j.metric(), definition.get().citation());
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
                    .map(MetricSchemaBuilder::words).orElse(c == null ? null : c.definition() + suffix);
                cols.add(new SchemaCard.Column(column, types.getOrDefault(column, "numeric"), column, title + ", by "
                    + String.join(", ", keys) + ": " + (c == null ? measure : c.definition()) + suffix
                    + " — the figure of the row's group, the same on each of its rows, not the row's own", null, List.of()));
                joined.add(new SchemaCard.Joined(column, j.metric(), title, keys, on, words, rowPerGroup));
            });
        }
        return joined;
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
     * carries {@code _resolution IS NULL}, not one of the four states — a query that only branches
     * on those four would silently omit exactly the rows the "how many were not resolved" question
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
            "resolved", List.of("resolved", "ambiguous", "unresolved_no_rule", "unresolved_provider")));
    }
}

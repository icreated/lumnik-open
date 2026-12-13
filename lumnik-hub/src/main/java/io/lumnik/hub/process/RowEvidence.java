package io.lumnik.hub.process;

import io.lumnik.common.text.Text;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifest.ColumnMeta;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.HeldByNames;
import io.lumnik.hub.metric.MetricWatermark;
import io.lumnik.hub.metric.MetricWatermark.Dated;
import io.lumnik.hub.sql.TemporalText;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What a decision on a row freezes of what it decided on (#2411), under {@code evidence.row} as a metric decision's
 * result is under {@code evidence.metric}: each value it cites — the lines', the message's and the fields' columns —
 * with the unit and the instant it was measured, as its Entity's column declares them ({@code columns.<col>.unit},
 * {@code observed_at}); then the date of the data it was read from, the oldest of what the sources beneath the row
 * attest ({@link MetricWatermark#dateOf}, the rule every « data as of » follows), with the source holding it as opaque
 * ids (#2400). A row of an Entity joining a metric or computing a formula adds what {@link MetricJoinEvidence} cites of
 * them, beside, and those values are cited there only, with their definition. A row of a table cites its values, with
 * no unit, and its table's date.
 */
final class RowEvidence {

    private RowEvidence() {}

    static Map<String, Object> of(Connection c, long tenant, ProcessConsumer.Rule rule, Set<String> cited,
                                  Map<String, Object> content, DecideBatch batch) {
        String table = rule.process().onTable();
        String entity = EntityViewCompiler.entityNameFromView(table);
        Optional<EntityManifest> m = entity == null ? Optional.empty() : batch.entity(c, tenant, entity);
        Set<String> own = new LinkedHashSet<>(cited);
        m.ifPresent(e -> own.removeIf(col -> e.formulaOf(col).isPresent()
            || e.metricJoins().stream().anyMatch(j -> j.map().containsValue(col))));
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("values", values(own, content, m.map(EntityManifest::columns).orElse(Map.of())));
        Optional<Dated> dated = batch.date(table, () -> dated(c, tenant, table, entity));
        row.put("as_of", dated.map(d -> d.at().toString()).orElse(null));
        Map<String, String> heldBy = dated.map(d -> HeldByNames.ids(d.heldBy())).orElse(null);
        if (heldBy != null) row.put(MetricDecisionEvidence.HELD_BY, heldBy);
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("row", row);
        Map<String, Object> joined = MetricJoinEvidence.of(c, tenant, rule, cited, content, batch);
        if (joined != null) evidence.putAll(joined);
        return evidence;
    }

    /** The date of the data beneath {@code table}: {@code entity}'s view, or a table when null. */
    private static Optional<Dated> dated(Connection c, long tenant, String table, String entity) {
        return entity == null ? MetricWatermark.dateOf(c, tenant, List.of(table), List.of())
            : MetricWatermark.reads(c, tenant, entity).flatMap(r -> MetricWatermark.dateOf(c, tenant, r.tables(),
                r.joined()));
    }

    /**
     * Each of {@code shown}, in its order, as the payload's {@code fields} writes it, with its {@code unit} and the
     * instant it was {@code observed_at} — null when its column declares none, or the row holds none. Pure.
     */
    static List<Map<String, Object>> values(Set<String> shown, Map<String, Object> row, Map<String, ColumnMeta> columns) {
        List<Map<String, Object>> values = new ArrayList<>();
        MessageTemplate.fields(shown, row).forEach((column, value) -> {
            ColumnMeta meta = columns.get(column);
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("column", column);
            v.put("value", value);
            v.put("unit", meta == null ? null : unit(meta, row));
            v.put("observed_at", meta == null || meta.observedAt() == null ? null
                : TemporalText.wire(row.get(meta.observedAt())));
            values.add(v);
        });
        return values;
    }

    /** A declared unit: its text, or the row's value of the column it names in braces; null when there is none. */
    private static String unit(ColumnMeta meta, Map<String, Object> row) {
        String column = meta.unitColumn();
        if (column == null) return meta.unit();
        Object value = row.get(column);
        String text = value == null ? null : MessageTemplate.text(value);
        return Text.blank(text) ? null : text;
    }
}

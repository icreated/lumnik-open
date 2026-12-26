package io.lumnik.hub.process;

import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.view.ViewFilter;

import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * #2426: what a decision says of the members of its row's group, frozen when it decides — a zone's silent detectors.
 * The group's members are read as the tenant reads their view; those its lines hold for at the decision's instant are
 * counted, ordered, and the first ones listed, each with its fields as a row's values are cited ({@link RowEvidence}):
 * value, unit, when it was measured. A reading past its validity is unknown to the lines, as on the row (#2419).
 *
 * <pre>
 * "members": { "entity": "FireDetector", "read": 3, "matched": 2,
 *              "listed": [ [ {"column": "detector", "value": "D-141", ...}, ... ], ... ] }
 * </pre>
 * {@code capped} is present, true, when the group held more members than a decision reads; {@code unknown} counts the
 * members whose lines are unknown (a value never read), when there are some. Members that cannot be read (their Entity
 * applied again without a column, or gone) leave {@code {"entity", "unread"}}: the decision is made all the same.
 */
final class MemberEvidence {

    private static final Logger LOG = Logger.getLogger(MemberEvidence.class);

    static final String MEMBERS = "members";

    private MemberEvidence() {}

    /** What a decision says of members it could not read: never a reason to hold the decision back. */
    static final String UNREAD = "the members' view could not be read when it decided";

    static Map<String, Object> of(Connection c, long tenant, String scope, DecisionMembers d, Map<String, Object> row, Instant at,
                                  RowEntryWriter.Rows rows, DecideBatch batch) {
        if (!batch.carried(c, tenant, scope, d.view())) return unread(d);   // the members left the scope (#2729)
        Object key = row.get(d.rowColumn());
        List<Map<String, Object>> read;
        try {
            read = key == null ? List.of()
                : rows.rowsWhere(d.view(), d.memberColumn(), MessageTemplate.text(key), FusedRowReader.MEMBERS_READ + 1);
        } catch (RuntimeException e) {
            // the members' Entity applied again without a column, or gone, since the Process: the decision stands
            LOG.warnf(e, "process members: %s could not be read", d.view());
            return unread(d);
        }
        boolean capped = read.size() > FusedRowReader.MEMBERS_READ;
        if (capped) read = read.subList(0, FusedRowReader.MEMBERS_READ);
        List<ViewFilter> lines = d.when().stream().map(ViewFilter::parseProcessCondition).toList();
        Validity validity = batch.validity(c, tenant, d.view());
        List<Map<String, Object>> matched = new ArrayList<>();
        int unknown = 0;
        for (Map<String, Object> m : read) {
            ProcessRuleEvaluator.Verdict v = ProcessRuleEvaluator.verdict(validity.masked(m, at), lines, at);
            if (v == ProcessRuleEvaluator.Verdict.TRUE) matched.add(m);
            else if (v == ProcessRuleEvaluator.Verdict.UNKNOWN) unknown++;
        }
        if (d.order() != null) matched.sort(Comparator.comparing(m -> m.get(d.order()), MemberEvidence::compare));
        Map<String, EntityManifest.ColumnMeta> metas = batch.entity(c, tenant,
            EntityViewCompiler.entityNameFromView(d.view())).map(EntityManifest::columns).orElse(Map.of());
        LinkedHashSet<String> fields = new LinkedHashSet<>(d.fields());
        List<List<Map<String, Object>>> listed = matched.stream().limit(d.limit())
            .map(m -> RowEvidence.values(fields, m, metas)).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("entity", d.entity());
        out.put("read", read.size());
        if (capped) out.put("capped", true);
        out.put("matched", matched.size());
        if (unknown > 0) out.put("unknown", unknown);
        out.put("listed", listed);
        return out;
    }

    private static Map<String, Object> unread(DecisionMembers d) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("entity", d.entity());
        out.put("unread", UNREAD);
        return out;
    }

    /**
     * Smallest first, an empty value last; two numbers by their value, two values of one kind by their order, any other
     * pair by their text.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int compare(Object a, Object b) {
        if (a == null || b == null) return a == null ? (b == null ? 0 : 1) : -1;
        if (a instanceof Number x && b instanceof Number y) {
            try {
                return new BigDecimal(x.toString()).compareTo(new BigDecimal(y.toString()));
            } catch (NumberFormatException notFinite) {
                // NaN or an infinity: by text, as any other pair
            }
        }
        if (a instanceof Comparable ca && a.getClass().equals(b.getClass())) return ca.compareTo(b);
        return String.valueOf(a).compareTo(String.valueOf(b));
    }
}

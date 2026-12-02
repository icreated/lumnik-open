package io.lumnik.hub.metric;

import io.lumnik.hub.metric.AcrossColumns.Role;
import io.lumnik.hub.sql.SqlIdentifiers;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdents;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * The class distributions of a metric's cuts (#2191), as the business app reads them: the read plan, built from the
 * citation of the version expected before the view is locked; the optional class selector, validated against it; the
 * one SQL statement that reads every distribution; and the assembly of its rows, each declared label in its order,
 * bounded by whole partitions. A cut's figures are companions the view already holds: nothing sums them. An
 * over_time class (#2249) has none, so its figures are counted over the same locked view, by its label: its groups,
 * and its share of the measure its series follows.
 */
final class MetricDistributions {

    private MetricDistributions() {}

    /** At most this many class figures in a response: every declared label of every cut, for each partition shown. */
    static final int MAX_FIGURES = 500;

    private static final String CLASS = "class";
    private static final String UNCLASSIFIED = "unclassified";
    static final String WITHIN = "within.";
    private static final String WITHIN_NULL = "withinNull";

    /** A type as PostgreSQL's {@code format_type} prints one: words, digits, a precision, an array mark. */
    private static final Pattern PG_TYPE = Pattern.compile("[a-z][a-z0-9_ ]*(\\([0-9, ]+\\))?( [a-z ]+)?(\\[\\])*");

    /**
     * One cut: its entry, its rank among the cuts, its labels, the measure it reads, its columns by role, and whether its
     * figures are {@code counted} at read (an over_time class: only its {@link Role#LABEL} column).
     */
    record Cut(String entry, int ordinal, List<String> labels, String measure, Map<Role, String> columns,
               boolean counted) {
        String column(Role role) {
            return columns.get(role);
        }
    }

    /**
     * One class of one partition, chosen by the caller; a null {@code label} is the groups the cut leaves out (#2249);
     * a key's {@code Optional.empty()} is SQL {@code NULL}.
     */
    record Selector(Cut cut, String label, Map<String, Optional<String>> within) {}

    /** What one read of a metric's distributions needs, at the version it was built from. */
    record Plan(int version, List<String> within, List<Cut> cuts, Optional<Selector> selector) {}

    /** One class: its size, its share of the classified groups and its share of the value; a share may be null. */
    record ClassFigure(String label, long count, BigDecimal countShare, BigDecimal share) {}

    /**
     * One cut in one partition: the measure it reads, the groups classified, those left out, every declared class in
     * order. The measure is served so a reader never parses the cut's definition (#2195).
     */
    record CutDistribution(String entry, String measure, long population, long unclassified, List<ClassFigure> classes) {}

    /**
     * One partition: its keys as the rows give them ({@code within}), as PostgreSQL's text to send back
     * ({@code selector}, null for {@code NULL}), and each cut in manifest order.
     */
    record Distribution(Map<String, Object> within, Map<String, String> selector, List<CutDistribution> cuts) {}

    /** Every partition read, and whether at least one whole partition was left out. */
    record Distributions(List<Distribution> partitions, boolean truncated) {}

    /**
     * The read plan of a metric whose citation is {@code citation} at {@code version}, with the selector of
     * {@code query} (the request's query parameters); empty when the metric has no cut and nothing is selected.
     * A selector it cannot read is refused naming the parameter, never echoing a value.
     */
    static Optional<Plan> plan(StoredCitation citation, int version, Map<String, List<String>> query) {
        List<StoredCitation.AcrossEntry> entries = citation.cuts();
        List<StoredCitation.OverTimeEntry> series = citation.seriesClasses();
        boolean selecting = query.keySet().stream().anyMatch(MetricDistributions::selectorParameter);
        if (entries.isEmpty() && series.isEmpty()) {
            if (selecting) throw new IllegalArgumentException((query.containsKey(UNCLASSIFIED) ? UNCLASSIFIED : CLASS)
                + ": this metric has no cut to open a class of");
            return Optional.empty();
        }
        List<Cut> cuts = new ArrayList<>();
        for (StoredCitation.AcrossEntry e : entries) {
            Map<Role, String> columns = new EnumMap<>(Role.class);
            for (StoredCitation.CitedColumn c : e.columns()) if (c.role() != null) columns.put(c.role(), c.column());
            cuts.add(new Cut(e.entry(), cuts.size(), List.copyOf(e.labels()), measureOf(e.definition()), columns, false));
        }
        for (StoredCitation.OverTimeEntry e : series)
            cuts.add(new Cut(e.entry(), cuts.size(), List.copyOf(e.labels()), e.of(),
                Map.of(Role.LABEL, e.classColumn()), true));
        List<String> within = entries.isEmpty() ? List.of() : List.copyOf(entries.get(0).within());
        Optional<Selector> selector = selecting ? Optional.of(selector(cuts, within, query)) : Optional.empty();
        return Optional.of(new Plan(version, within, List.copyOf(cuts), selector));
    }

    private static boolean selectorParameter(String name) {
        return name.equals(CLASS) || name.equals(UNCLASSIFIED) || name.equals(WITHIN_NULL) || name.startsWith(WITHIN);
    }

    /** The measure a cut reads: its expanded definition starts {@code pareto(<m>,} or {@code quantile(<m>,}. */
    private static String measureOf(String definition) {
        int open = definition.indexOf('(');
        int comma = definition.indexOf(',', open);
        if (open < 0 || comma < 0) throw new IllegalStateException("a cut's definition names no measure");
        return definition.substring(open + 1, comma);
    }

    private static Selector selector(List<Cut> cuts, List<String> within, Map<String, List<String>> query) {
        List<String> classes = query.getOrDefault(CLASS, List.of());
        List<String> unclassified = query.getOrDefault(UNCLASSIFIED, List.of());
        if (!classes.isEmpty() && !unclassified.isEmpty())
            throw new IllegalArgumentException(CLASS + " and " + UNCLASSIFIED + " each open groups of a cut: give one");
        Cut cut;
        String label;
        if (!unclassified.isEmpty()) {
            // the groups the cut leaves out (#2249): their label is null, so they have their own parameter
            if (unclassified.size() != 1)
                throw new IllegalArgumentException(UNCLASSIFIED + " must be given once, as <cut>");
            cut = cut(cuts, UNCLASSIFIED, unclassified.get(0));
            label = null;
        } else {
            if (classes.size() != 1) throw new IllegalArgumentException(CLASS + " must be given once, as <cut>:<label>");
            String value = classes.get(0);
            int colon = value.indexOf(':');
            if (colon < 0) throw new IllegalArgumentException(CLASS + " must be <cut>:<label>");
            cut = cut(cuts, CLASS, value.substring(0, colon));
            label = value.substring(colon + 1);
            if (!cut.labels().contains(label))
                throw new IllegalArgumentException(CLASS + " names no label of " + cut.entry() + " ("
                    + String.join(", ", cut.labels()) + ")");
        }

        Set<String> declared = Set.copyOf(within);
        List<String> nulls = query.getOrDefault(WITHIN_NULL, List.of());
        for (String name : query.keySet())
            if (name.startsWith(WITHIN) && !declared.contains(name.substring(WITHIN.length())))
                throw new IllegalArgumentException(noKey(name, within));
        for (String key : nulls)
            if (!declared.contains(key)) throw new IllegalArgumentException(noKey(WITHIN_NULL, within));
        Map<String, Optional<String>> keys = new LinkedHashMap<>();
        for (String key : within) {
            List<String> values = query.getOrDefault(WITHIN + key, List.of());
            long nulled = nulls.stream().filter(key::equals).count();
            if (values.size() + nulled == 0)
                throw new IllegalArgumentException(WITHIN + key + " (or " + WITHIN_NULL + "=" + key + ") is required");
            if (values.size() + nulled > 1)
                throw new IllegalArgumentException((values.isEmpty() ? WITHIN_NULL : WITHIN + key) + " gives " + key
                    + " more than once");
            keys.put(key, values.isEmpty() ? Optional.empty() : Optional.of(values.get(0)));
        }
        return new Selector(cut, label, keys);
    }

    /** The cut {@code entry} names, or a refusal naming {@code parameter} and the metric's cuts. */
    private static Cut cut(List<Cut> cuts, String parameter, String entry) {
        return cuts.stream().filter(c -> c.entry().equals(entry)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException(parameter + " names no cut of this metric ("
                + cuts.stream().map(Cut::entry).collect(Collectors.joining(", ")) + ")"));
    }

    /** A partition parameter naming no key of this metric; a metric without {@code within} takes none. */
    private static String noKey(String parameter, List<String> within) {
        return within.isEmpty() ? "within: this metric takes no partition key"
            : parameter + " names no partition key of this metric (" + String.join(", ", within) + ")";

    }

    /**
     * Every distribution of {@code p} over {@code view} in one statement: one {@code SELECT DISTINCT} per cut (one over
     * every cut at once would cross their labels), ordered by partition, then cut, then declared label, the unclassified
     * last; its one parameter is the {@code LIMIT}.
     */
    static String distributionSql(Plan p, String view) {
        List<String> parts = new ArrayList<>();
        for (Cut c : p.cuts()) {
            if (c.counted()) {
                parts.add(countedSql(p, c));
                continue;
            }
            List<String> select = new ArrayList<>();
            select.add("SELECT DISTINCT " + c.ordinal() + " AS " + quoteIdent("_cut"));
            for (int i = 0; i < p.within().size(); i++) {
                String key = quoteIdent(p.within().get(i));
                select.add(key);
                select.add(quoteIdent("_sel" + i));
            }
            String label = quoteIdent(c.column(Role.LABEL));
            select.add(label + " AS " + quoteIdent("_label"));
            StringBuilder rank = new StringBuilder("CASE ").append(label);
            for (int i = 0; i < c.labels().size(); i++)
                rank.append(" WHEN ").append(quoteLiteral(c.labels().get(i))).append(" THEN ").append(i);
            select.add(rank.append(" END AS ").append(quoteIdent("_rank")).toString());
            select.add(quoteIdent(c.column(Role.CLASS_COUNT)) + " AS " + quoteIdent("_count"));
            select.add(quoteIdent(c.column(Role.CLASS_COUNT_SHARE)) + " AS " + quoteIdent("_count_share"));
            select.add(quoteIdent(c.column(Role.CLASS_SHARE)) + " AS " + quoteIdent("_share"));
            select.add(quoteIdent(c.column(Role.CLASSIFIED)) + " AS " + quoteIdent("_population"));
            select.add(quoteIdent(c.column(Role.UNCLASSIFIED)) + " AS " + quoteIdent("_unclassified"));
            parts.add(String.join(", ", select) + " FROM v");
        }
        List<String> order = new ArrayList<>();
        for (String key : p.within()) order.add(quoteIdent(key) + " NULLS LAST");
        order.add(quoteIdent("_cut"));
        order.add(quoteIdent("_rank") + " NULLS LAST");
        // a live metric's view computes once, not once per cut, and only the columns read are held; each partition key
        // carries ONE text per SQL partition (10 and 10.0 are one), the selector sent back and what groups the rows
        List<String> held = new ArrayList<>();
        for (int i = 0; i < p.within().size(); i++) {
            String key = quoteIdent(p.within().get(i));
            held.add(key);
            held.add("min(" + key + "::text) OVER (PARTITION BY " + key + ") AS " + quoteIdent("_sel" + i));
        }
        List<String> columns = new ArrayList<>();
        for (Cut c : p.cuts()) {
            if (c.counted()) {
                columns.add(c.column(Role.LABEL));
                columns.add(OverTimeColumns.name(c.entry(), new SeriesStatistic.Mean().suffix()));
                columns.add(OverTimeColumns.name(c.entry(), OverTimeColumns.PERIOD_COUNT));
                continue;
            }
            for (Role r : List.of(Role.LABEL, Role.CLASS_COUNT, Role.CLASS_COUNT_SHARE, Role.CLASS_SHARE, Role.CLASSIFIED,
                    Role.UNCLASSIFIED))
                columns.add(c.column(r));
        }
        held.add(quoteIdents(columns));
        return "WITH v AS MATERIALIZED (SELECT " + String.join(", ", held) + " FROM " + view + ") SELECT * FROM ("
            + String.join(" UNION ALL ", parts) + ") d ORDER BY " + String.join(", ", order) + " LIMIT ?";
    }

    /**
     * A counted class's rows of {@link #distributionSql}: one per label of each partition (the unclassified groups' one
     * with a null label), the same columns a cut's companions give. Among a partition's classified groups: each class's
     * count and its share of them, and its share of the demand the series read in its window, each group's mean times
     * its periods (null when that sum is not above 0) — never the measure over all history, which the window never saw.
     */
    private static String countedSql(Plan p, Cut c) {
        String label = quoteIdent(c.column(Role.LABEL));
        String measure = "(" + quoteIdent(OverTimeColumns.name(c.entry(), new SeriesStatistic.Mean().suffix())) + " * "
            + quoteIdent(OverTimeColumns.name(c.entry(), OverTimeColumns.PERIOD_COUNT)) + ")";
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < p.within().size(); i++) {
            keys.add(quoteIdent(p.within().get(i)));
            keys.add(quoteIdent("_sel" + i));
        }
        String partition = p.within().isEmpty() ? " OVER ()"
            : " OVER (PARTITION BY " + String.join(", ", p.within().stream().map(SqlIdentifiers::quoteIdent).toList()) + ")";
        String classified = "sum(CASE WHEN " + label + " IS NOT NULL THEN count(*) END)" + partition;
        String value = "sum(CASE WHEN " + label + " IS NOT NULL THEN sum(" + measure + "::numeric) END)" + partition;
        StringBuilder rank = new StringBuilder("CASE ").append(label);
        for (int i = 0; i < c.labels().size(); i++)
            rank.append(" WHEN ").append(quoteLiteral(c.labels().get(i))).append(" THEN ").append(i);
        List<String> select = new ArrayList<>();
        select.add("SELECT " + c.ordinal() + " AS " + quoteIdent("_cut"));
        select.addAll(keys);
        select.add(label + " AS " + quoteIdent("_label"));
        select.add(rank.append(" END AS ").append(quoteIdent("_rank")).toString());
        select.add("count(*) AS " + quoteIdent("_count"));
        select.add("CASE WHEN " + label + " IS NOT NULL THEN 100 * count(*)::numeric / " + classified + " END AS "
            + quoteIdent("_count_share"));
        select.add("CASE WHEN " + label + " IS NOT NULL AND " + value + " > 0 THEN 100 * sum(" + measure
            + "::numeric) / " + value + " END AS " + quoteIdent("_share"));
        select.add("coalesce(" + classified + ", 0) AS " + quoteIdent("_population"));
        select.add("coalesce(sum(CASE WHEN " + label + " IS NULL THEN count(*) END)" + partition + ", 0) AS "
            + quoteIdent("_unclassified"));
        List<String> groupBy = new ArrayList<>(keys);
        groupBy.add(label);
        return String.join(", ", select) + " FROM v GROUP BY " + String.join(", ", groupBy);
    }

    /**
     * The selected class in its partition, as a {@code WHERE}: the label, then each key cast to the type
     * {@code keyTypes} gives it, read from the locked view's catalogue; {@code IS NULL} for a null key.
     */
    static String rowsWhere(Plan p, Map<String, String> keyTypes) {
        Selector s = p.selector().orElseThrow();
        List<String> where = new ArrayList<>();
        where.add(quoteIdent(s.cut().column(Role.LABEL)) + (s.label() == null ? " IS NULL" : " = ?"));
        s.within().forEach((key, value) -> {
            where.add(quoteIdent(key) + (value.isPresent() ? " = " + cast(keyTypes.get(key)) : " IS NULL"));
        });
        return String.join(" AND ", where);
    }

    /** {@code CAST(? AS type)}, for a type only as PostgreSQL's {@code format_type} prints one. */
    static String cast(String type) {
        if (type == null || !PG_TYPE.matcher(type).matches())
            throw new IllegalStateException("a partition key has no type PostgreSQL prints");
        return "CAST(? AS " + type + ")";
    }

    /** The values {@link #rowsWhere} binds, in its order. */
    static List<Object> rowsBinds(Plan p) {
        Selector s = p.selector().orElseThrow();
        List<Object> binds = new ArrayList<>();
        if (s.label() != null) binds.add(s.label());
        s.within().values().forEach(v -> v.ifPresent(binds::add));
        return binds;
    }

    /** A class's groups come largest first: the measure the cut reads, descending. */
    static String rowsOrder(Plan p) {
        return quoteIdent(p.selector().orElseThrow().cut().measure()) + " DESC NULLS LAST";
    }

    /** The figures one partition renders: every declared label of every cut. */
    private static int figures(Plan p) {
        return p.cuts().stream().mapToInt(c -> c.labels().size()).sum();
    }

    /** How many whole partitions fit {@link #MAX_FIGURES}; at least one (a partition renders 40 at most). */
    static int partitionsFitting(Plan p) {
        return Math.max(1, MAX_FIGURES / figures(p));
    }

    /**
     * The {@code LIMIT} of {@link #distributionSql}: a partition reads at most a row per label and an unclassified row per
     * cut, so one partition more than fit is always read whole, and a partition the limit cuts is never one shown.
     */
    static int sqlLimit(Plan p) {
        return (partitionsFitting(p) + 1) * (figures(p) + p.cuts().size());
    }

    /**
     * The partitions of {@code rows}, read by {@link #distributionSql}, grouped by their selector (the one text of
     * each SQL partition, never a cell's own scale or identity): each cut with every declared label in order, a label
     * no group holds synthesised. When the SQL limit was {@code reached}, the last partition, read in part, is dropped;
     * past {@code maxPartitions}, the rest. Either way {@code truncated} says some whole partition is left out.
     */
    static Distributions assemble(Plan p, List<Map<String, Object>> rows, int maxPartitions, boolean reached) {
        List<List<Map<String, Object>>> partitions = new ArrayList<>();
        List<Object> current = null;
        for (Map<String, Object> r : rows) {
            List<Object> key = new ArrayList<>();
            for (int i = 0; i < p.within().size(); i++) key.add(r.get("_sel" + i));
            if (current == null || !current.equals(key)) {
                partitions.add(new ArrayList<>());
                current = key;
            }
            partitions.getLast().add(r);
        }
        if (reached && !partitions.isEmpty()) partitions.removeLast();
        boolean truncated = reached || partitions.size() > maxPartitions;
        List<Distribution> out = new ArrayList<>();
        for (List<Map<String, Object>> part : partitions.subList(0, Math.min(maxPartitions, partitions.size())))
            out.add(partition(p, part));
        return new Distributions(List.copyOf(out), truncated);
    }

    private static Distribution partition(Plan p, List<Map<String, Object>> rows) {
        Map<String, Object> within = new LinkedHashMap<>();
        Map<String, String> selector = new LinkedHashMap<>();
        for (int i = 0; i < p.within().size(); i++) {
            within.put(p.within().get(i), rows.get(0).get(p.within().get(i)));
            Object text = rows.get(0).get("_sel" + i);
            selector.put(p.within().get(i), text == null ? null : text.toString());
        }
        List<CutDistribution> cuts = new ArrayList<>();
        for (Cut c : p.cuts()) {
            List<Map<String, Object>> of = rows.stream()
                .filter(r -> ((Number) r.get("_cut")).intValue() == c.ordinal()).toList();
            long population = of.isEmpty() ? 0 : number(of.get(0).get("_population"));
            long unclassified = of.isEmpty() ? 0 : number(of.get(0).get("_unclassified"));
            Map<String, Map<String, Object>> byLabel = new LinkedHashMap<>();
            for (Map<String, Object> r : of) if (r.get("_label") != null) byLabel.put(r.get("_label").toString(), r);
            boolean sharesDefined = byLabel.values().stream().anyMatch(r -> r.get("_share") != null);
            List<ClassFigure> classes = new ArrayList<>();
            for (String label : c.labels()) {
                Map<String, Object> r = byLabel.get(label);
                classes.add(r != null
                    ? new ClassFigure(label, number(r.get("_count")), decimal(r.get("_count_share")),
                        decimal(r.get("_share")))
                    : new ClassFigure(label, 0, population > 0 ? BigDecimal.ZERO : null,
                        population > 0 && sharesDefined ? BigDecimal.ZERO : null));
            }
            cuts.add(new CutDistribution(c.entry(), c.measure(), population, unclassified, List.copyOf(classes)));
        }
        return new Distribution(within, selector, List.copyOf(cuts));
    }

    private static long number(Object cell) {
        return cell == null ? 0 : ((Number) cell).longValue();
    }

    private static BigDecimal decimal(Object cell) {
        return switch (cell) {
            case null -> null;
            case BigDecimal d -> d;
            case Number n -> new BigDecimal(n.toString());
            default -> new BigDecimal(cell.toString());
        };
    }
}

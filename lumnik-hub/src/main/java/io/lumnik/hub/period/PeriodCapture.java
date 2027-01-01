package io.lumnik.hub.period;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityFormulaCitation;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.JoinedWindows;
import io.lumnik.hub.entity.MetricJoiners;
import io.lumnik.hub.entity.TableScope;
import io.lumnik.hub.metric.MetricColumns;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricReader;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.StoredCitation;
import io.lumnik.hub.metric.StoredCitation.Unfolded;
import io.lumnik.hub.period.CloseSnapshot.Subject;
import io.lumnik.hub.period.CloseSnapshotStore.Refused;
import io.lumnik.hub.period.TierResolution.Membership;
import io.lumnik.hub.process.BandTable;
import io.lumnik.hub.process.MessageTemplate;
import io.lumnik.hub.process.MetricDecisionEvidence;
import io.lumnik.hub.process.MetricDecisionEvidence.Citation;
import io.lumnik.hub.process.MetricJoinEvidence;
import io.lumnik.hub.process.MetricProcessFit;
import io.lumnik.hub.process.MetricProcessFit.Fits;
import io.lumnik.hub.process.ProcessConsumer.Rule;
import io.lumnik.hub.process.ProcessManifestStore;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.process.ProcessRuleEvaluator;
import io.lumnik.hub.process.SourceRows;
import io.lumnik.hub.process.Validity;
import io.lumnik.hub.process.watch.PublishedPoints;
import io.lumnik.hub.sql.TemporalText;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.view.ViewFilter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import io.quarkus.agroal.DataSource;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteTable;

/**
 * Closes a period (#2302): in one transaction and one snapshot ({@code REPEATABLE READ}, as {@code lumnik_app} under
 * the tenant's RLS), every subject of the tiers' source is read, each tier's condition evaluated on the captured row
 * with the Processes' own evaluator — never their remembered state — the tier resolved, each figure cited as a decision
 * cites it, the freshness attested, and the close written in the same transaction. A value that cannot be read
 * honestly (a metric with no result, a definition not found, a source that cannot be read) refuses the close « not
 * ready »; a business value that is null evaluates {@code UNKNOWN}.
 */
@ApplicationScoped
public class PeriodCapture {

    /** At most this many subjects in one close. */
    public static final int MAX_SUBJECTS = 50_000;

    /** Rows fetched at a time from an Entity's view. */
    private static final int FETCH = 1000;

    @Inject AgroalDataSource ds;   // lumnik_app: the source's own RLS applies, and the close's grants
    @Inject @DataSource("admin") AgroalDataSource adminDs;   // holds what the close reads in its scope
    @Inject CloseSnapshotStore store;
    @Inject ProcessManifestStore processes;
    @Inject MetricProcessFit fit;

    private int maxSubjects = MAX_SUBJECTS;

    /** Sets the cap, returning the one before: a test lowers it (through the bean, never its proxy's field). */
    int maxSubjects(int max) {
        int before = maxSubjects;
        maxSubjects = max;
        return before;
    }

    /** What the source gave: its metrics' header, the freshness, and every subject judged. */
    private record Captured(List<Map<String, Object>> metrics, List<Map<String, Object>> freshness,
                            List<Subject> subjects) {}

    /**
     * Closes {@code request} for {@code tenant}. {@code mayClose} decides on each tier's scope before anything of the
     * source is read, or of the Process said: one it refuses is « no process », as an absent one. Refusals are
     * {@link Refused}.
     */
    public CloseSnapshot close(long tenant, Long closedBy, PeriodRequest request, Predicate<String> mayClose) {
        try {
            // Held on a transaction around the close's own, to its commit (#2761): the close reads one snapshot, and what
            // it waited for inside it would not be seen. Its Processes are resolved here to know what to hold.
            return Jdbc.transaction(adminDs, "PeriodCapture.held", held -> {
                PeriodTiers.Resolved asked = PeriodTiers.resolve(held, tenant, request, processes, mayClose);
                if ("metric".equals(asked.source().kind())) MetricStore.hold(held, tenant, asked.source().name());
                else if (!TableScope.held(held, tenant, asked.scope(), asked.processes().getFirst().onTable()))
                    throw new Refused(409, TableScope.left(asked.scope(), asked.processes().getFirst().onTable()));
                return closeHeld(tenant, closedBy, request, mayClose, asked);
            });
        } catch (RuntimeException e) {
            throw store.refusal(e, tenant, request.name(), request.replaces()).orElseThrow(() -> e);
        }
    }

    private CloseSnapshot closeHeld(long tenant, Long closedBy, PeriodRequest request, Predicate<String> mayClose,
                                    PeriodTiers.Resolved asked) {
        return Jdbc.transaction(ds, "PeriodCapture.close", c -> {
            Jdbc.repeatableRead(c);   // the transaction's first statement: one snapshot for everything below
            TenantRlsScope.applyToOwnTransaction(c, tenant);
            // the cut: the transaction's own instant, the database's clock the runs' ends are written in
            Instant cut = Jdbc.queryOne(c, "PeriodCapture.cut", "SELECT now()", ps -> { },
                rs -> Jdbc.instant(rs, 1)).orElseThrow();
            PeriodTiers.Resolved tiers = PeriodTiers.resolve(c, tenant, request, processes, mayClose);
            if (!tiers.scope().equals(asked.scope()) || !tiers.source().equals(asked.source()))
                throw new Refused(409, "the period's processes were applied again while it closed; close it again");
            Judge judge = Judge.of(tiers, cut);
            Captured captured = "entity".equals(tiers.source().kind())
                ? entity(c, tenant, tiers, judge) : metric(c, tenant, tiers, judge);
            CloseSnapshot close = new CloseSnapshot(request.name(), tiers.scope(), tiers.source(), tiers.tiers(),
                tiers.defaultTier(), captured.metrics(), captured.freshness(), cut, closedBy,
                request.replaces(), null, captured.subjects().size(), captured.subjects());
            store.insert(c, tenant, close);
            return close;
        });
    }

    /** The tiers in priority order, each with its condition parsed once, and the default. */
    private record Judge(List<String> names, List<List<ViewFilter>> conditions, String defaultTier, Instant cut) {

        /** A line reading the clock (#2409) is judged at the close's cut, the instant the snapshot stands for. */
        static Judge of(PeriodTiers.Resolved tiers, Instant cut) {
            return new Judge(tiers.tiers().stream().map(CloseSnapshot.Tier::name).toList(), tiers.conditions(),
                tiers.defaultTier(), cut);
        }

        /** Each tier's condition on the captured row, then the tier; the row itself is not kept. */
        Subject judged(Map<String, Object> subject, List<Map<String, Object>> values, Map<String, Object> content) {
            Map<String, Membership> membership = new LinkedHashMap<>();
            Map<String, String> said = new LinkedHashMap<>();
            for (int i = 0; i < names.size(); i++) {
                Membership m = TierResolution.of(ProcessRuleEvaluator.verdict(content, conditions.get(i), cut));
                membership.put(names.get(i), m);
                said.put(names.get(i), m.name());
            }
            return new Subject(subject, TierResolution.resolve(names, membership, defaultTier), said, values);
        }
    }

    // ── An Entity's view ─────────────────────────────────────────────────────────────────────────

    private Captured entity(Connection c, long tenant, PeriodTiers.Resolved tiers, Judge judge)
        throws SQLException {
        String view = tiers.processes().getFirst().onTable();
        EntityManifest entity = MetricJoiners.storedEntity(c, tenant, tiers.source().name())
            .orElseThrow(() -> notReady("entity " + tiers.source().name() + " cannot be read"));
        if (entity.match() == null || entity.match().isEmpty())
            throw notReady("entity " + tiers.source().name() + " names its rows by resolution, not by a match key");
        if (!Jdbc.exists(c, "PeriodCapture.view", "SELECT 1 WHERE to_regclass(?) IS NOT NULL", ps -> ps.setString(1, view)))
            throw notReady("the view of entity " + tiers.source().name() + " cannot be read");

        // what the tiers' Processes read and show: their conditions, their messages, their fields (the #2305 rule);
        // a band table's every band and its default
        Set<String> asked = new LinkedHashSet<>();
        for (StoredProcess p : tiers.processes()) asked.addAll(Rule.of(p).columnsRead());
        // a formula is read through its operands: the metrics they come from are read, cited and awaited like any other.
        // The match key and the `_` columns are left out of the expanded set: a formula over one must not bring it back.
        Set<String> read = new LinkedHashSet<>(entity.withFormulaOperands(asked));
        read.removeAll(entity.match());
        read.removeIf(column -> column.startsWith("_"));

        // the joins whose columns a tier reads: a joined metric no tier reads neither holds the close back nor is cited
        List<EntityManifest.MetricJoin> joins = entity.metricJoins().stream()
            .filter(j -> j.map().values().stream().anyMatch(read::contains)).toList();
        List<Map<String, Object>> metrics = new ArrayList<>();
        Map<String, StoredCitation> citations = new LinkedHashMap<>();
        for (EntityManifest.MetricJoin j : joins) {
            MetricReader.JoinedGeneration g = MetricReader.joinedGeneration(c, tenant, j.metric())
                .orElseThrow(() -> notReady(MetricStore.withoutResult(c, tenant, j.metric())));
            StoredCitation citation = MetricStore.citationAt(c, tenant, j.metric(), g.definitionVersion())
                .orElseThrow(() -> notReady("the definition of metric " + j.metric() + " (version "
                    + g.definitionVersion() + ") cannot be found"));
            metrics.add(MetricDecisionEvidence.head(j.metric(), citation.title(), g.definitionVersion(), g.id(),
                text(g.asOf()), text(g.computedAt())));
            citations.put(j.metric(), citation);
        }

        // a formula's definition is the same on every subject: unfolded once per close; each windows text read once too
        Map<String, Unfolded> definitions = EntityFormulaCitation.unfoldings(entity, read, citations);
        JoinedWindows.Memo windows = new JoinedWindows.Memo();
        Validity validity = Validity.of(entity);
        List<Subject> subjects = new ArrayList<>();
        String order = String.join(", ", entity.match().stream().map(m -> quoteIdent(m)).toList());
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + quoteTable(view) + " ORDER BY " + order
            + " LIMIT ?")) {
            ps.setFetchSize(FETCH);   // a page at a time; each row judged, then let go
            ps.setInt(1, maxSubjects + 1);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (subjects.size() == maxSubjects) throw tooMany(tiers);
                    Map<String, Object> content = SourceRows.toMap(rs);
                    Map<String, Object> subject = new LinkedHashMap<>();
                    for (String m : entity.match()) subject.put(m, content.get(m));
                    // a reading past its validity tiers nothing by its last value, as for the row Processes (#2419)
                    subjects.add(judge.judged(subject,
                        entityValues(entity, joins, citations, read, definitions, windows, content),
                        validity.masked(content, judge.cut())));
                }
            }
        }
        return new Captured(metrics, PeriodFreshness.of(c, tenant, tiers.source().name()), subjects);
    }

    /**
     * Each figure read, in the read order: a joined one as a decision cites it; an Entity's own one as a decision writes
     * it ({@code TemporalText.wire}: an instant to the microsecond, in UTC), its column's description as definition.
     * {@code windows}: the close's, each windows text read once.
     */
    private static List<Map<String, Object>> entityValues(EntityManifest entity, List<EntityManifest.MetricJoin> joins,
                                                          Map<String, StoredCitation> citations, Set<String> read,
                                                          Map<String, Unfolded> definitions, JoinedWindows.Memo windows,
                                                          Map<String, Object> content) {
        Map<String, Map<String, Object>> byColumn = new LinkedHashMap<>();
        for (EntityManifest.MetricJoin j : joins)
            for (Map<String, Object> v : MetricJoinEvidence.values(citations.get(j.metric()), j, read, content,
                windows)) {
                Map<String, Object> cited = new LinkedHashMap<>(v);
                cited.remove(MetricDecisionEvidence.PARTS);   // #2369: a decision's, as the metric's values' (#2362)
                cited.put("metric", j.metric());
                byColumn.put((String) v.get("column"), cited);
            }
        // a formula has several metrics: none is its own, its definition names them
        for (Map<String, Object> v : EntityFormulaCitation.valuesOf(entity, read, content, definitions, citations,
            windows)) {
            Map<String, Object> cited = new LinkedHashMap<>(v);
            cited.remove(MetricDecisionEvidence.PARTS);
            cited.put("metric", null);
            byColumn.put((String) v.get("column"), cited);
        }
        List<Map<String, Object>> values = new ArrayList<>();
        for (String column : read) {
            Map<String, Object> cited = byColumn.get(column);
            if (cited == null) {
                cited = new LinkedHashMap<>();
                EntityManifest.ColumnMeta meta = entity.columns() == null ? null : entity.columns().get(column);
                cited.put("column", column);
                cited.put("value", TemporalText.wire(content.get(column)));
                cited.put("unit", null);
                cited.put("definition", meta == null ? null : meta.description());
                cited.put("metric", null);
            }
            values.add(cited);
        }
        return values;
    }

    // ── A metric ─────────────────────────────────────────────────────────────────────────────────

    private Captured metric(Connection c, long tenant, PeriodTiers.Resolved tiers, Judge judge) {
        List<Fits> fits = new ArrayList<>();
        for (StoredProcess p : tiers.processes()) {
            switch (fit.check(c, tenant, p)) {
                case Fits f -> fits.add(f);
                case MetricProcessFit.Unfit u -> throw new Refused(409, "process " + p.name() + " does not fit metric "
                    + tiers.source().name() + ": " + u.reason());
            }
        }
        Fits first = fits.getFirst();
        List<String> keys = MetricColumns.keys(first.v());
        Set<String> read = new LinkedHashSet<>();
        for (int i = 0; i < fits.size(); i++) {
            StoredProcess p = tiers.processes().get(i);
            read.addAll(MetricDecisionEvidence.cited(fits.get(i).v(), fits.get(i).rule()));
            // a decision keeps the disputed count in its own field and leaves it out of its values; a close has no such
            // field, so a count its message or fields show is cited like any figure
            if (showsDisputed(p))
                read.add(MetricCompiler.DISPUTED_COLUMN);
        }
        read.removeAll(keys);

        List<Subject> subjects = new ArrayList<>();
        try (PublishedPoints points = PublishedPoints.open(c, tenant, first.metric().name(),
            first.metric().definitionVersion())) {
            if (points.generation() == null) throw notReady(MetricStore.withoutResult(c, tenant, first.metric().name()));
            Citation citation = MetricDecisionEvidence.citation(first.v());   // one for every point
            Map<String, Object> head = MetricDecisionEvidence.head(first.metric().name(), first.v().m().title(),
                first.metric().definitionVersion(), points.generation().id(), text(points.asOf()),
                text(points.computedAt()));
            MetricDecisionEvidence.withCoverage(head, citation, read, points.coverageAsOf());
            while (points.hasNext()) {
                if (subjects.size() == maxSubjects) throw tooMany(tiers);
                Map<String, Object> point = points.next();
                Map<String, Object> subject = new LinkedHashMap<>();
                for (String k : keys) subject.put(k, point.get(k));
                List<Map<String, Object>> values = new ArrayList<>();
                for (Map<String, Object> v : MetricDecisionEvidence.values(first.v(), citation, read, point)) {
                    Map<String, Object> cited = new LinkedHashMap<>(v);
                    // #2362: a decision's parts serve the app's « Pourquoi »; nothing reads them in a close, which
                    // would store each formula's text twice on each of up to MAX_SUBJECTS subjects
                    cited.remove(MetricDecisionEvidence.PARTS);
                    cited.put("metric", first.metric().name());
                    values.add(cited);
                }
                subjects.add(judge.judged(subject, values, point));
            }
            // the points come in no order: the subjects in their keys' order, as an Entity's come in its match key's
            Map<Subject, String> order = new IdentityHashMap<>();
            for (Subject x : subjects) order.put(x, keyText(x.subject(), keys));
            subjects.sort(Comparator.comparing(order::get));
            return new Captured(List.of(head), List.of(), subjects);
        }
    }

    /** Whether a message or a field of the Process, every band's and the default's for a table, shows the count. */
    private static boolean showsDisputed(StoredProcess p) {
        for (BandTable.Band b : p.table().worded()) if (shows(b.message(), b.fields())) return true;
        return false;
    }

    private static boolean shows(String message, List<String> fields) {
        return MessageTemplate.placeholders(message).contains(MetricCompiler.DISPUTED_COLUMN)
            || fields != null && fields.contains(MetricCompiler.DISPUTED_COLUMN);
    }

    /** An instant as a decision's evidence writes it; null stays null. */
    private static String text(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    private static String keyText(Map<String, Object> subject, List<String> keys) {
        StringBuilder text = new StringBuilder();
        for (String k : keys) text.append(subject.get(k)).append('\u0000');
        return text.toString();
    }

    private static Refused notReady(String what) {
        return new Refused(409, "not ready: " + what);
    }

    private Refused tooMany(PeriodTiers.Resolved tiers) {
        return new Refused(409, "a period holds at most " + maxSubjects + " subjects; " + tiers.source().kind() + " "
            + tiers.source().name() + " has more");
    }
}

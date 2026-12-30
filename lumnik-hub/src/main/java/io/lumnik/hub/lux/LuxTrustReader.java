package io.lumnik.hub.lux;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.SkipReason;
import io.lumnik.hub.connector.csv.CsvFileConnectorType;
import io.lumnik.hub.connector.delivery.DeliveryFact;
import io.lumnik.hub.connector.delivery.DeliveryObservations;
import io.lumnik.hub.connector.delivery.Expects;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.connector.domain.ConnectorRunStatus;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.lux.ContentDiff.Moved;
import io.lumnik.hub.metric.Availability;
import io.lumnik.hub.metric.LeftOut;
import io.lumnik.hub.metric.MetricCoverage;
import io.lumnik.hub.metric.MetricFreshness;
import io.lumnik.hub.metric.MetricMutations.Digest;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricWatermark;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The trust of one result (#2336): the streams beneath it, each judged by its facts ({@link TrustRules}); what is known
 * of the result itself — its date, its last computation, whether it holds what its tables and joined results hold
 * now ({@link ContentDiff}: its mutation digest against {@link MetricFreshness#digests}', which is {@code live}'s), and
 * for one cut at a coverage whether that coverage owes it a build ({@link MetricCoverage#owes}, #2643); and
 * the same of each joined result it read, followed by the id its digest names — by the live digest's when its own
 * cannot say. A writer whose runs carry no endpoint is lowered by its endpoints' worst delivery, never confirmed by it.
 * Read on the caller's admin connection, in its snapshot, the tenant bound by hand in every statement. SELECT only: never
 * {@code DeliveryJudgment.bringUpToDate} nor {@code MetricFreshness.judge}, which both write. The results of one answer
 * are read together ({@link #readAll}), whatever their number and the number of streams and connectors beneath: one
 * statement for their rows, one per entity they read and per metric those join, one for the counts of every table
 * beneath, one for every stream beneath those tables, one for every delivery expected beneath; per joined result
 * followed, its row, its metric and its last error, each once, and what it reads that was not read with them; per
 * entity of a result cut at a coverage, its source tables (one statement per entity on its source chain), whose
 * streams are among those already read.
 */
@ApplicationScoped
public class LuxTrustReader {

    private static final Logger LOG = Logger.getLogger(LuxTrustReader.class);

    /** The result G a verdict speaks of, and what is known of it: its id, its data's date, its last computation's error. */
    public record MetricTarget(String metric, String entity, Long generation, Instant asOf, String lastError) {

        public MetricTarget {
            Objects.requireNonNull(metric, "metric");
            Objects.requireNonNull(entity, "entity");
        }

        /** {@code metric} over {@code entity}, its result {@code g} as its read found it; none when {@code g} is null. */
        public static MetricTarget of(String metric, String entity, Availability g) {
            return g == null ? new MetricTarget(metric, entity, null, null, null)
                : new MetricTarget(metric, entity, g.generation(), g.asOf(), g.lastError());
        }
    }

    /**
     * How far G can be trusted: the worst reason's state, the date its sources attest, every reason, the healthy too.
     * {@code accepted} (#2720) is what the Entity left out of G and its source accepts: told, never judged.
     */
    public record TrustRead(TrustState state, Instant attestedUntil, List<TrustReason> reasons, List<TrustReason> accepted) {}

    /** How many metrics a path names at most: a joined result beyond is {@code attestation.depth}. */
    static final int DEPTH = 3;

    /** The statuses of a run that ended: one in progress attests nothing, and hides nothing either. */
    private static final String ENDED = Arrays.stream(ConnectorRunStatus.values())
        .filter(ConnectorRunStatus::isTerminal).map(s -> "'" + s.sqlValue() + "'").collect(Collectors.joining(", "));

    /**
     * #2441: whether a stream {@code s} lost a row that waits in the dead letters, neither replayed, discarded nor
     * erased ({@link SkipReason#BENIGN_NAMES} count for nothing). One probe per stream at the head of V144's index,
     * which says why: by endpoint, or for a writer with no endpoint by connector over the rows that carry none. The
     * tenant is checked on the row found, outside the probe, as {@code MetricCoverage} checks it.
     */
    private static final String LOST = lost();

    private static String lost() {
        String benign = SkipReason.BENIGN_NAMES.stream().map(n -> "'" + n + "'").collect(Collectors.joining(", "));
        String probe = "EXISTS (SELECT 1 FROM (SELECT d.tenant_id FROM connector.connector_dead_letter d "
            + "WHERE d.resolution IS NULL AND d.deleted_at IS NULL AND d.skip_reason NOT IN (" + benign + ") "
            + "AND d.connector_id = s.writer AND ";
        String first = " LIMIT 1) n WHERE n.tenant_id = s.tenant)";
        return "CASE WHEN s.endpoint IS NULL THEN " + probe + "d.endpoint_id IS NULL" + first
            + " ELSE " + probe + "d.endpoint_id = s.endpoint" + first + " END";
    }

    /**
     * #2442: whether rows a run of stream {@code s} read under a guessed encoding are still in it: its newest run that
     * says what it left the content as says {@code guessed} — no run read it again whole under a declared encoding
     * since. One probe per stream at the head of V146's index, as {@link #LOST}'s, the tenant checked on the run found.
     */
    private static final String GUESSED = guessed();

    private static String guessed() {
        String probe = "(SELECT n.e FROM (SELECT r.content_encoding AS e, r.tenant_id FROM connector.connector_run r "
            + "WHERE r.content_encoding IS NOT NULL AND ";
        String newest = " ORDER BY r.started_at DESC LIMIT 1) n WHERE n.tenant_id = s.tenant)";
        return "CASE WHEN s.endpoint IS NULL THEN " + probe + "r.connector_id = s.writer AND r.endpoint_id IS NULL"
            + newest + " ELSE " + probe + "r.endpoint_id = s.endpoint" + newest + " END = '"
            + ConnectorRun.CONTENT_GUESSED + "'";
    }

    /**
     * #2470: whether values the source carried are still missing from stream {@code s}: newest first, its first run that
     * read the file whole with no cell emptied, or emptied cells no person accepted missing, emptied them — an accepted
     * run is passed over, an older one still owes its own. One probe per stream at the head of V149's index, as
     * {@link #GUESSED}'s, the tenant checked on the run found.
     */
    private static final String CELLS = cells();

    private static String cells() {
        String probe = "(SELECT n.e FROM (SELECT r.content_cells AS e, r.tenant_id FROM connector.connector_run r "
            + "WHERE (r.content_cells = '" + ConnectorRun.CELLS_WHOLE + "' OR (r.content_cells = '"
            + ConnectorRun.CELLS_LOST + "' AND r.loss_accepted_at IS NULL)) AND ";
        String newest = " ORDER BY r.started_at DESC LIMIT 1) n WHERE n.tenant_id = s.tenant)";
        return "CASE WHEN s.endpoint IS NULL THEN " + probe + "r.connector_id = s.writer AND r.endpoint_id IS NULL"
            + newest + " ELSE " + probe + "r.endpoint_id = s.endpoint" + newest + " END = '"
            + ConnectorRun.CELLS_LOST + "'";
    }

    /**
     * Each stream beneath the tables bound first, as « data as of » counts them ({@link MetricCoverage#streams}), once per
     * table it writes, with the delivery its connector expects (a file connector's only), whether a run ever dated it
     * ({@link MetricCoverage#attestingRun}) and its last run that ran and ended, newest by start — one that never ran
     * (V60 {@code resolution_exempt}: a skipped re-fire, a run ended in the queue) says nothing of the source and hides
     * nothing (#2432): its endpoint's
     * ({@code idx_run_endpoint}), or for a writer with no endpoint its runs that carry none
     * ({@code idx_run_connector_started}). A stream is probed once whatever the number of its tables, and the tenant
     * checked on the run found, as {@code MetricCoverage} checks it. Each stream also says whether it lost rows still
     * waiting ({@link #LOST}), whether rows read under a guessed encoding remain ({@link #GUESSED}) and whether values
     * its runs emptied are still missing ({@link #CELLS}), and the coverage it attests ({@link MetricCoverage#of}),
     * which the materialised {@code streams} already holds. Bound: the
     * tables twice and the tenant ({@link MetricCoverage#bindStreams}), then the tenant of the connectors.
     */
    static final String SQL = "WITH " + MetricCoverage.streams() + ", heads AS (SELECT s.writer, s.endpoint, "
        + MetricCoverage.attestingRun() + " AS attested, " + LOST + " AS lost, " + GUESSED + " AS guessed, " + CELLS + " AS cells, "
        + "last.status, last.ended_at "
        + "FROM (SELECT DISTINCT tenant, writer, endpoint, attested_at FROM streams) s LEFT JOIN LATERAL (SELECT n.status, n.ended_at "
        + "FROM ((SELECT r.status, r.ended_at, r.tenant_id FROM connector.connector_run r WHERE r.endpoint_id = s.endpoint "
        + "AND r.status IN (" + ENDED + ") AND NOT r.resolution_exempt AND r.started_at IS NOT NULL "
        + "ORDER BY r.started_at DESC LIMIT 1) UNION ALL "
        + "(SELECT r.status, r.ended_at, r.tenant_id FROM connector.connector_run r WHERE s.endpoint IS NULL "
        + "AND r.connector_id = s.writer AND r.endpoint_id IS NULL AND r.status IN (" + ENDED + ") "
        + "AND NOT r.resolution_exempt AND r.started_at IS NOT NULL ORDER BY r.started_at DESC LIMIT 1)) n "
        + "WHERE n.tenant_id = s.tenant) last ON true) "
        + "SELECT s.t, s.writer, s.writer_name, s.endpoint, s.endpoint_name, "
        + "CASE WHEN c.type_id = '" + CsvFileConnectorType.TYPE_ID + "' THEN c.config->'expects' END, h.attested, "
        + "h.status, h.ended_at, h.lost, h.guessed, h.cells, s.covered_at, s.whole_file, s.attested_at, s.stepped_back_from "
        + "FROM streams s JOIN heads h ON h.writer = s.writer AND h.endpoint IS NOT DISTINCT FROM s.endpoint "
        + "JOIN connector.connector c ON c.id = s.writer AND c.tenant_id = ?";

    /** One stream and one table it writes: an endpoint of a writer, or the writer itself when its runs carry none. */
    private record Stream(String table, UUID writer, String writerName, UUID endpoint, String endpointName,
                          String expects, boolean attested, String lastStatus, Instant lastEnded, boolean lost,
                          boolean guessed, boolean cells, Instant coveredAt, boolean wholeFile, Instant attestedAt,
                          Instant steppedBackFrom) {

        String component() {
            return endpoint == null ? "connector:" + writerName : "endpoint:" + writerName + "/" + endpointName;
        }

        /** Whether its connector declares an expected delivery, judged as {@link DeliveryObservations} judges it. */
        boolean declares() {
            return Expects.stored(expects).isPresent();
        }

        /**
         * Whether it is an endpoint whose delivery is expected: one with no observation kept is {@code UNCHECKED}. A
         * writer whose runs carry no endpoint expects none of its own ({@link Snapshot#delivery}).
         */
        boolean expected() {
            return endpoint != null && declares();
        }
    }

    /**
     * A result's own row, read by its id: its metric, the definition version it was computed from, its data's date, its
     * mutation digest, null from before V107, and the coverage it was cut at with the instant that coverage owes it a
     * build from, both null when cut at none; and what the Entity left out of it, null from before V157 (#2720).
     */
    private record Row(String metric, int definitionVersion, Instant asOf, String mutations, String fingerprint,
                       Instant rebuildAt, List<LeftOut> leftOut, Instant coverage) {}

    /** Results by id, the tenant's only. Bound: the ids (a bigint array), the tenant. */
    private static final String ROWS = "SELECT id, metric, definition_version, as_of, mutations::text, "
        + "coverage_fingerprint, coverage_rebuild_at, left_out::text, coverage_as_of FROM core.metric_generation "
        + "WHERE id = ANY (?) AND tenant_id = ?";

    @Inject DeliveryObservations deliveries;
    @Inject MetricStore metrics;

    /** Test seam (#2336): runs between the digests' counts and the streams' facts, on the answer's thread. */
    volatile Runnable betweenReads = () -> {};

    /** The trust of {@code target} for {@code tenant}; {@code attestedUntil} is the target's {@code asOf}. */
    public TrustRead read(Connection admin, long tenant, MetricTarget target) {
        return readAll(admin, tenant, List.of(target)).get(target.metric());
    }

    /**
     * The trust of each of {@code targets}, one per metric, by metric: each as {@link #read} judges it alone, what they
     * read beneath them read once for them all ({@link Snapshot}), in the caller's one snapshot ({@link #oneSnapshot}).
     */
    public Map<String, TrustRead> readAll(Connection admin, long tenant, Collection<MetricTarget> targets) {
        oneSnapshot(admin);
        Snapshot snapshot = new Snapshot(admin, tenant, targets);
        Map<String, TrustRead> trusts = new HashMap<>();
        for (MetricTarget target : targets) {
            List<TrustReason> reasons = new ArrayList<>();
            int streams = result(snapshot, target, List.of(), reasons);
            List<TrustReason> accepted = new ArrayList<>(leftOut(snapshot, target, reasons));
            accepted.addAll(steppedBack(snapshot, target));
            trusts.put(target.metric(), new TrustRead(TrustRules.state(reasons, streams), target.asOf(),
                List.copyOf(reasons), List.copyOf(accepted)));
        }
        return trusts;
    }

    /**
     * Each source of one file beneath {@code target}'s own tables that holds an export older than one it held before
     * (#2840), with both dates: the figure and its date are that export's, so it lowers nothing, and a person is told.
     */
    private static List<TrustReason> steppedBack(Snapshot snapshot, MetricTarget target) {
        List<String> entity = List.of("metric:" + target.metric(), "entity:" + target.entity());
        return snapshot.digest(target.entity()).map(live -> snapshot.written(List.copyOf(live.counts().keySet()))).orElse(List.of())
            .stream().filter(s -> s.steppedBackFrom() != null)
            .collect(Collectors.toMap(Stream::component, s -> s, (first, _) -> first, LinkedHashMap::new)).values().stream()
            .map(s -> TrustReason.steppedBack(s.writer(), with(with(entity, "table:" + s.table()), s.component()),
                s.attestedAt(), s.steppedBackFrom())).toList();
    }

    /**
     * Adds the reasons of {@code target}, its paths continuing {@code above}, then those of each joined result its digest
     * names: the number of streams judged beneath them all. Its own row is read by its generation, none when it has
     * none, or when no row has that id any more — a newer result was published since, which deleted it. Paths
     * run {@code metric:}, {@code entity:} (the target's, the views between not shown), then {@code table:} and the
     * stream — a stream writing several tables beneath goes through the first by name — or a joined {@code metric:}. A
     * stored digest the hub cannot read is {@code evaluation.error} on the result, logged, never compared as « same ».
     * What lies beneath is judged whatever G's digest says: the streams, and the joined results G's digest names — or,
     * when it names none it can be read for (no G, G gone, no digest, an unreadable one, one from before #2349 with
     * no {@code joined} entry), those standing now, the ones the live digest names. A G cut at a coverage is
     * {@code result.behind} on its entity once its sources' coverage owes it a build ({@link MetricCoverage#owes}).
     */
    private int result(Snapshot snapshot, MetricTarget target, List<String> above, List<TrustReason> reasons) {
        List<String> metric = with(above, "metric:" + target.metric());
        List<String> entity = with(metric, "entity:" + target.entity());
        if (target.lastError() != null) {
            reasons.add(TrustReason.on(ReasonCodes.COMPUTATION_FAILED, TrustState.FAILED, metric));
        }
        if (target.asOf() == null) reasons.add(TrustReason.on(ReasonCodes.ATTESTATION_NONE, TrustState.UNKNOWN, metric));
        // no entity the tenant reads, or one whose reads end in no table (a cycle): nothing beneath, never « same »
        Optional<Digest> live = snapshot.digest(target.entity());
        if (live.isEmpty() || live.get().counts().isEmpty()) {
            reasons.add(TrustReason.on(ReasonCodes.ATTESTATION_NONE, TrustState.UNKNOWN, entity));
            return 0;
        }
        Optional<Row> row = snapshot.row(target.metric(), target.generation());
        String recorded = row.map(Row::mutations).orElse(null);
        JsonNode now = live.get().node();
        // until G's own digest says which joined results it read, those standing now are followed
        Map<String, Long> joinedResults = ContentDiff.joined(now);
        if (target.generation() == null) {
            // a date with no result to read it from: nothing proves what that result holds
            if (target.asOf() != null) {
                reasons.add(TrustReason.on(ReasonCodes.RESULT_UNPROVEN, TrustState.UNKNOWN, metric));
            }
        } else if (row.isEmpty()) {
            reasons.add(TrustReason.on(ReasonCodes.RESULT_BEHIND, TrustState.UNKNOWN, metric));
        } else if (recorded == null) {
            reasons.add(TrustReason.on(ReasonCodes.RESULT_UNPROVEN, TrustState.UNKNOWN, metric));
        } else {
            try {
                JsonNode stored = ContentDiff.digest(recorded);
                // beneath the entity: each table, each joined metric, or the entity itself when no metric says how
                Moved moved = ContentDiff.moved(stored, now);
                List<List<String>> behind = new ArrayList<>();
                moved.tables().forEach(t -> behind.add(with(entity, "table:" + t)));
                moved.joinedMetrics().forEach(m -> behind.add(with(entity, "metric:" + m)));
                if (moved.joinedWhole()) behind.add(entity);
                behind.forEach(p -> reasons.add(TrustReason.on(ReasonCodes.RESULT_BEHIND, TrustState.UNKNOWN, p)));
                // a digest from before #2349 names no joined result at all: those standing now are still followed
                if (stored.has(MetricWatermark.JOINED)) joinedResults = ContentDiff.joined(stored);
            } catch (IllegalStateException unreadable) {
                // never compared as « same »; which joined results G read is lost: those that stand now are judged
                LuxLog.failure(LOG, metric.get(metric.size() - 1), "its stored digest is unreadable", unreadable);
                reasons.add(TrustReason.on(ReasonCodes.EVALUATION_ERROR, TrustState.UNKNOWN, metric));
            }
        }
        int streams = streams(snapshot, List.copyOf(live.get().counts().keySet()), entity, reasons);
        // #2643: cut at a coverage, G moves when the coverage does, its content unchanged: behind once it owes a build
        Row r = row.orElse(null);
        TrustReason coverage = TrustReason.on(ReasonCodes.RESULT_BEHIND, TrustState.UNKNOWN, entity);
        if (r != null && r.fingerprint() != null && !reasons.contains(coverage)
            && MetricCoverage.owes(snapshot.coverage(target.entity()), r.fingerprint(), r.rebuildAt(), r.coverage())) {
            reasons.add(coverage);   // once: the entity's content may have said it already (a joined result moved)
        }
        // #2840: a source stepped back to an export older than G's date, with the same rows: behind until G is dated by it
        if (target.asOf() != null && !reasons.contains(coverage)
            && snapshot.written(List.copyOf(live.get().counts().keySet())).stream()
                .anyMatch(s -> s.steppedBackFrom() != null && s.attestedAt().isBefore(target.asOf()))) {
            reasons.add(coverage);
        }
        // and a joined result dated before G stepped back since G read it (#2840): a date only moves on otherwise
        if (target.asOf() != null && !reasons.contains(coverage) && joinedResults.entrySet().stream()
                .flatMap(j -> snapshot.row(j.getKey(), j.getValue()).stream())
                .anyMatch(j -> j.asOf() != null && j.asOf().isBefore(target.asOf()))) {
            reasons.add(coverage);
        }
        for (Map.Entry<String, Long> j : joinedResults.entrySet()) {
            streams += joined(snapshot, j.getKey(), j.getValue(), entity, reasons);
        }
        return streams;
    }

    /**
     * #2720: what the Entity left out of {@code target}'s own result: added to {@code reasons}, but for what its source
     * accepts, returned. A result with no counts proves nothing of it: {@code result.unproven}, once. A joined result's is
     * not told: a figure over the Entity reads no joined value, but for a {@code previous} window (a known gap).
     */
    private static List<TrustReason> leftOut(Snapshot snapshot, MetricTarget target, List<TrustReason> reasons) {
        Optional<Row> row = snapshot.row(target.metric(), target.generation());
        if (row.isEmpty()) return List.of();
        List<String> metric = List.of("metric:" + target.metric());
        if (row.get().leftOut() == null) {
            TrustReason unproven = TrustReason.on(ReasonCodes.RESULT_UNPROVEN, TrustState.UNKNOWN, metric);
            if (!reasons.contains(unproven)) reasons.add(unproven);
            return List.of();
        }
        List<TrustReason> accepted = new ArrayList<>();
        for (LeftOut l : row.get().leftOut())
            (l.accepted() ? accepted : reasons).add(told(l, with(metric, "entity:" + target.entity())));
        return List.copyOf(accepted);
    }

    /**
     * {@code l} as Lux tells it: a source's rows without their key on its table (on the Entity, when the source is one's
     * view), a column's values in an unknown unit on the Entity.
     */
    private static TrustReason told(LeftOut l, List<String> entity) {
        TrustState state = l.accepted() ? TrustState.ATTESTED : TrustState.UNKNOWN;
        if (l.table() == null) return TrustReason.leftOut(ReasonCodes.CONTENT_UNITS_UNKNOWN, state, entity, l.column(), l.rows());
        String inner = EntityViewCompiler.entityNameFromView(l.table());
        return TrustReason.leftOut(ReasonCodes.CONTENT_KEYS_MISSING, state,
            with(entity, inner == null ? "table:" + l.table() : "entity:" + inner), null, l.rows());
    }

    /**
     * Adds the reasons of {@code metric}'s result a digest names ({@code generation}, null when the build read none),
     * its paths continuing {@code above}: the number of streams beneath it. A metric already on the path is not
     * followed again, its reasons are there; one beyond {@link #DEPTH} is {@code attestation.depth}. A result deleted
     * since is not followed: the live digest names another result (its {@code result.behind}). A metric the tenant
     * does not read is {@code attestation.none} on it: nothing beneath it can be named, never trusted by default. A
     * result of an older definition version than the metric's is {@code result.behind} on it (#2645).
     */
    private int joined(Snapshot snapshot, String metric, Long generation, List<String> above,
                       List<TrustReason> reasons) {
        String node = "metric:" + metric;
        if (above.contains(node)) return 0;
        if (above.stream().filter(n -> n.startsWith("metric:")).count() >= DEPTH) {
            reasons.add(TrustReason.on(ReasonCodes.ATTESTATION_DEPTH, TrustState.UNKNOWN, with(above, node)));
            return 0;
        }
        Optional<Row> row = snapshot.row(metric, generation);
        if (generation != null && row.isEmpty()) return 0;
        Optional<StoredMetric> stored = snapshot.metric(metric);
        if (stored.isEmpty()) {
            reasons.add(TrustReason.on(ReasonCodes.ATTESTATION_NONE, TrustState.UNKNOWN, with(above, node)));
            return 0;
        }
        if (row.isPresent() && row.get().definitionVersion() != stored.get().definitionVersion()) {
            TrustReason older = TrustReason.on(ReasonCodes.RESULT_BEHIND, TrustState.UNKNOWN, with(above, node));
            if (!reasons.contains(older)) reasons.add(older);   // once: a joined result that moved said it already
        }
        MetricTarget target = new MetricTarget(metric, stored.get().entity(), generation,
            row.map(Row::asOf).orElse(null), snapshot.lastError(metric));
        return result(snapshot, target, above, reasons);
    }

    /**
     * Judges each stream beneath {@code tables}, its path continuing {@code entity}; a table no stream writes is
     * {@code attestation.none}. The number of streams judged.
     */
    private int streams(Snapshot snapshot, List<String> tables, List<String> entity, List<TrustReason> reasons) {
        List<Stream> rows = snapshot.written(tables);
        Set<String> written = rows.stream().map(Stream::table).collect(Collectors.toSet());
        for (String table : tables) {
            if (!written.contains(table)) {
                reasons.add(TrustReason.on(ReasonCodes.ATTESTATION_NONE, TrustState.UNKNOWN,
                    with(entity, "table:" + table)));
            }
        }
        Map<String, Stream> streams = new LinkedHashMap<>();
        for (Stream s : rows) {
            streams.merge(s.writer() + "/" + s.endpoint(), s, (a, b) -> a.table().compareTo(b.table()) <= 0 ? a : b);
        }
        List<Stream> beneath = streams.values().stream().sorted(Comparator.comparing(Stream::component)).toList();
        snapshot.readDeliveries(beneath);
        for (Stream s : beneath) {
            reasons.addAll(TrustRules.reasons(facts(s, with(with(entity, "table:" + s.table()), s.component()),
                snapshot.delivery(s))));
        }
        return beneath.size();
    }

    /**
     * What is known of a stream. An expectation declared whose observation is not kept yet (its reconcile lost, the next
     * sweep's to make) is {@code UNCHECKED}, with no deadline known: never « none declared ». A stored state this hub
     * does not read is logged, its stream's.
     */
    private static EndpointFacts facts(Stream s, List<String> path, DeliveryFact d) {
        if (d != null) {
            if (d.state() == DeliveryFact.State.UNREADABLE) {
                LOG.warnf("lux: %s on %s: its delivery's stored state is none this hub reads",
                    ReasonCodes.EVALUATION_ERROR, s.component());
            }
            return new EndpointFacts(s.component(), s.writer(), path, d.state(), d.streakSince(), d.zone(),
                d.lastJudged(), s.lastStatus(), s.lastEnded(), s.attested(), s.lost(), s.guessed(), s.cells());
        }
        return new EndpointFacts(s.component(), s.writer(), path, s.expected() ? DeliveryFact.State.UNCHECKED : null,
            null, null, null, s.lastStatus(), s.lastEnded(), s.attested(), s.lost(), s.guessed(), s.cells());
    }

    /**
     * What one answer's results read beneath them, in the caller's snapshot, each read once (#2336). For every target
     * at once, before any is judged: their rows, their digests ({@link MetricFreshness#digests}), the streams beneath
     * every table those name, the deliveries those streams expect — one statement each. A joined result followed reads
     * what was not read with them, by the same statements. Each statement answers each id, table or connector on its
     * own, and each result keeps only its own: what a result is told does not depend on the others read with it.
     */
    private final class Snapshot {

        private final Connection admin;
        private final long tenant;
        /** By id: empty when no row of the tenant has it any more. */
        private final Map<Long, Optional<Row>> rows = new HashMap<>();
        private final Map<String, Optional<Digest>> digests = new HashMap<>();
        /** By table: the streams that write it, none when no stream does. */
        private final Map<String, List<Stream>> written = new HashMap<>();
        /** The connectors whose deliveries are read, and those deliveries by endpoint, and by connector in name order. */
        private final Set<UUID> expecting = new HashSet<>();
        private final Map<UUID, DeliveryFact> delivered = new HashMap<>();
        private final Map<UUID, List<DeliveryFact>> deliveredOf = new HashMap<>();
        /** By name, of the joined results followed: their metric, and their last computation's error. */
        private final Map<String, Optional<StoredMetric>> stored = new HashMap<>();
        private final Map<String, Optional<String>> lastErrors = new HashMap<>();
        /** By entity, of the results cut at a coverage: its sources' coverage now. */
        private final Map<String, MetricCoverage.Coverage> coverages = new HashMap<>();

        Snapshot(Connection admin, long tenant, Collection<MetricTarget> targets) {
            this.admin = admin;
            this.tenant = tenant;
            readRows(targets.stream().map(MetricTarget::generation).filter(Objects::nonNull).toList());
            digests.putAll(MetricFreshness.digests(admin, tenant, targets.stream().map(MetricTarget::entity).toList()));
            betweenReads.run();
            Set<String> tables = new LinkedHashSet<>();
            digests.values().forEach(d -> d.ifPresent(digest -> tables.addAll(digest.counts().keySet())));
            readDeliveries(written(List.copyOf(tables)));
        }

        /**
         * {@code metric}'s result {@code generation} of the tenant, by its id; empty when there is none, or when no row
         * has it any more.
         */
        Optional<Row> row(String metric, Long generation) {
            if (generation == null) return Optional.empty();
            if (!rows.containsKey(generation)) readRows(List.of(generation));
            return rows.get(generation).filter(r -> r.metric().equals(metric));
        }

        /** {@code entity}'s digest now ({@link MetricFreshness#digests}); empty when the tenant reads no such entity. */
        Optional<Digest> digest(String entity) {
            return digests.computeIfAbsent(entity, e -> MetricFreshness.digests(admin, tenant, List.of(e)).get(e));
        }

        /**
         * {@code entity}'s sources' coverage now, as the build walks it ({@link MetricCoverage#walk}), from the streams
         * read beneath its tables, a superset of its source tables ({@link MetricWatermark#sourceTables}); once.
         */
        MetricCoverage.Coverage coverage(String entity) {
            return coverages.computeIfAbsent(entity, e -> {
                List<String> tables = MetricWatermark.sourceTables(admin, tenant, e);
                return MetricCoverage.of(tables, written(tables).stream()
                    .map(s -> new MetricCoverage.Covered(s.table(), s.writer(), s.endpoint(), s.coveredAt(),
                        s.wholeFile())).toList());
            });
        }

        /** The tenant's metric {@code name}; empty when it reads none. */
        Optional<StoredMetric> metric(String name) {
            return stored.computeIfAbsent(name, n -> metrics.find(admin, tenant, n));
        }

        /**
         * The error of {@code metric}'s last computation, kept on its pending obligation
         * ({@code MetricRefreshStore.advise}); null when none.
         */
        String lastError(String metric) {
            return lastErrors.computeIfAbsent(metric, m -> Jdbc.queryOne(admin, "LuxTrustReader.lastError",
                "SELECT last_error FROM core.metric_refresh WHERE tenant_id = ? AND metric = ?", ps -> {
                    ps.setLong(1, tenant);
                    ps.setString(2, m);
                }, rs -> rs.getString(1))).orElse(null);
        }

        /** The streams beneath {@code tables}, once per table each writes. */
        List<Stream> written(List<String> tables) {
            List<String> unread = tables.stream().filter(t -> !written.containsKey(t)).distinct().toList();
            if (!unread.isEmpty()) {
                Map<String, List<Stream>> read = streamsOf(unread).stream().collect(Collectors.groupingBy(Stream::table));
                for (String table : unread) written.put(table, read.getOrDefault(table, List.of()));
            }
            return new LinkedHashSet<>(tables).stream().flatMap(t -> written.get(t).stream()).toList();
        }

        /** Reads the deliveries of the connectors beneath that expect one, each connector once. */
        void readDeliveries(Collection<Stream> beneath) {
            Map<UUID, Object> unread = new HashMap<>();
            for (Stream s : beneath) {
                if (s.declares() && !expecting.contains(s.writer())) unread.putIfAbsent(s.writer(), s.expects());
            }
            if (!unread.isEmpty()) {
                for (DeliveryFact f : deliveries.facts(admin, tenant, unread)) {
                    delivered.put(f.endpointId(), f);
                    deliveredOf.computeIfAbsent(f.connectorId(), k -> new ArrayList<>()).add(f);
                }
                expecting.addAll(unread.keySet());
            }
        }

        /**
         * The delivery of {@code s}, read before ({@link #readDeliveries}): its endpoint's, null when none is kept. A
         * writer whose runs carry no endpoint stands for a table none of its endpoints counts for, so their deliveries
         * are of other tables: the worst of them — the first by name among the worst — when it lowers the trust, and
         * none when it is healthy or none is kept: healthy elsewhere attests nothing here.
         */
        DeliveryFact delivery(Stream s) {
            if (s.endpoint() != null) return delivered.get(s.endpoint());
            return deliveredOf.getOrDefault(s.writer(), List.of()).stream()
                .max(Comparator.comparing(DeliveryFact::state))
                .filter(worst -> worst.state() != DeliveryFact.State.HEALTHY).orElse(null);
        }

        private void readRows(List<Long> ids) {
            if (ids.isEmpty()) return;
            ids.forEach(id -> rows.put(id, Optional.empty()));
            Jdbc.query(admin, "LuxTrustReader.rows", ROWS, ps -> {
                ps.setArray(1, ps.getConnection().createArrayOf("bigint", ids.toArray()));
                ps.setLong(2, tenant);
            }, rs -> Map.entry(rs.getLong(1), new Row(rs.getString(2), rs.getInt(3), Jdbc.instant(rs, 4),
                rs.getString(5), rs.getString(6), Jdbc.instant(rs, 7), LeftOut.parse(rs.getString(8)),
                Jdbc.instant(rs, 9))))
                .forEach(e -> rows.put(e.getKey(), Optional.of(e.getValue())));
        }

        private List<Stream> streamsOf(List<String> tables) {
            return Jdbc.query(admin, "LuxTrustReader.streams", SQL, ps -> {
                int next = MetricCoverage.bindStreams(ps, 1, tables, tenant);
                ps.setLong(next, tenant);   // the connectors
            }, rs -> new Stream(rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getObject(4, UUID.class), rs.getString(5), rs.getString(6), rs.getBoolean(7), rs.getString(8),
                Jdbc.instant(rs, 9), rs.getBoolean(10), rs.getBoolean(11), rs.getBoolean(12), Jdbc.instant(rs, 13),
                rs.getBoolean(14), Jdbc.instant(rs, 15), Jdbc.instant(rs, 16)));
        }
    }

    /**
     * Refuses to read outside one {@code REPEATABLE READ} transaction (#2336): the reader asks, never trusts its caller.
     * Read committed, a run ending between the digests' counts and the streams' facts would read its delivery healthy
     * over a result that does not hold its rows — attested, then confirmed.
     */
    private static void oneSnapshot(Connection admin) {
        try {
            if (admin.getAutoCommit() || admin.getTransactionIsolation() != Connection.TRANSACTION_REPEATABLE_READ) {
                throw new IllegalStateException("LuxTrustReader reads in one REPEATABLE READ transaction");
            }
        } catch (SQLException e) {
            throw new IllegalStateException(Jdbc.failureText("LuxTrustReader.snapshot", e), e);
        }
    }

    private static List<String> with(List<String> path, String node) {
        List<String> longer = new ArrayList<>(path);
        longer.add(node);
        return List.copyOf(longer);
    }
}

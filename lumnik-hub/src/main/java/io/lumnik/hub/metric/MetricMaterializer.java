package io.lumnik.hub.metric;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityDefinitionLock;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricCoverage.Coverage;
import io.lumnik.hub.metric.MetricFreshness.Live;
import io.lumnik.hub.metric.MetricManifest.Grain;
import io.lumnik.hub.metric.MetricMutations.Digest;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.metric.MetricWatermark.Watermark;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.unit.UnitsStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Builds one generation of a materialised metric for one tenant, then publishes it (#2156): one generation is one
 * snapshot, and a slow build never publishes over a newer one.
 *
 * <p><b>Build.</b> One {@code REPEATABLE READ} transaction on the {@code default} pool, as {@code lumnik_app} bound to
 * the tenant (RLS, never {@code BYPASSRLS}), under its own statement timeout: the obligation, the manifest, the
 * watermarks and the points are read in one snapshot, and the generation ({@code current = false}) and its points are
 * written together. Before that snapshot is taken, the build locks the metric's compute view, {@code ACCESS SHARE},
 * which PostgreSQL extends to every relation the view reads: a table-rewriting DDL (a {@code reshape}) can no longer
 * commit between the snapshot and the reads, which would leave the old snapshot reading the rewritten table empty. It
 * then tries, without waiting, the advisory lock {@code metric-build:<tenant>:<metric>}, held to its commit: a build
 * another worker already runs is not started twice. That lock only saves work; correctness is the publish's. It answers
 * the obligation as its snapshot reads it, a newer token than the one claimed included; one already served is not
 * built again.
 *
 * <p><b>Publish.</b> A short transaction of its own, the entity's definition lock then the metric's, both shared (the
 * order of every metric path), then this tenant and metric's publish lock, exclusive, so two publishes compare and set
 * one after the other. The generation becomes current only while the manifest is still at the version it was built at,
 * valid and materialised, and no current generation answered a request as new as its own ({@code request_seq >= S}).
 * Otherwise it is deleted and the build ends {@code superseded}. A publish that promoted writes, in its transaction,
 * one {@code metric.published} event ({@link MetricPublishedEvent}, #2210): a refused or rolled-back one writes none.
 *
 * <p><b>DDL takes precedence.</b> A build holds {@code ACCESS SHARE} on the compute view, the entity's view and its
 * {@code t_*} tables; an exclusive lock waiting behind it would queue every later reader. So the build runs under a
 * name of its own ({@code application_name}, a fresh token, local to it), and everything after its lock under a
 * {@link BuildWatchdog}, which cancels its query when a backend waits on it: the build ends {@code ddl_preempted}, due
 * again shortly. Any other cancellation (the statement timeout) is a {@code timeout}. The lock's own wait, before the
 * watchdog runs, yields by itself: past its {@code lock_timeout} the build ends {@code ddl_preempted} too.
 *
 * <p>A failure anywhere rolls the build back whole: no generation and no point of it is ever seen, the current one, if
 * any, keeps serving, and the obligation backs off ({@link MetricRefreshStore#ended}).
 *
 * <p><b>Recheck.</b> A run that ends after the build's snapshot finds its obligation pending, and its hook does
 * nothing: the build answers for it. So once a build that produced a generation has ended its obligation (published,
 * or refused by its publish), the decision is taken again ({@link MetricRefreshStore#recheck}, #2170), after that
 * ending's commit and in a transaction of its own: a run that ended before it is seen, one that ends after finds no
 * obligation and judges itself.
 */
@ApplicationScoped
public class MetricMaterializer {

    private static final Logger LOG = Logger.getLogger(MetricMaterializer.class);

    /** SQLSTATE {@code query_canceled}: what {@code statement_timeout} raises, and the watchdog's cancellation. */
    private static final String QUERY_CANCELED = "57014";

    /** SQLSTATE {@code lock_not_available}: the build's lock waited past {@link #LOCK_WAIT}. */
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    /** How long the build's lock waits behind a DDL: no watchdog runs yet, so the lock yields to it by itself. */
    private static final Duration LOCK_WAIT = Duration.ofSeconds(1);

    @Inject AgroalDataSource defaultDs;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricViewCompiler compiler;
    @Inject BuildWatchdog watchdog;
    @Inject MeterRegistry registry;

    @ConfigProperty(name = "lumnik.metric.materialize.timeout", defaultValue = "2m")
    Duration timeout;

    @ConfigProperty(name = "lumnik.metric.materialize.max-points", defaultValue = "1000000")
    int maxPoints;

    /** Where a test hook runs ({@link #hookForTest}). */
    enum Stage {
        /** Inside the build, once its lock and its snapshot are taken. */
        BUILD,
        /** Inside the watchdog's window, before the points. */
        WATCHED,
        /** Between the build's commit and the publish: no connection, the hook gets {@code null}. */
        BETWEEN_BUILD_AND_PUBLISH,
        /** Inside the publish once its checks passed, under its locks. */
        PUBLISH
    }

    /** The test seams, at most one per stage. */
    private final Map<Stage, Jdbc.TxBody> hooks = new ConcurrentHashMap<>();

    void onStart(@Observes StartupEvent ev) {
        validate();
    }

    /** Both settings at least 1: a zero {@code statement_timeout} would switch the budget off, not make it tight. */
    void validate() {
        if (timeout.toMillis() < 1)
            throw new IllegalStateException("lumnik.metric.materialize.timeout must be at least 1ms, was " + timeout);
        if (maxPoints < 1)
            throw new IllegalStateException("lumnik.metric.materialize.max-points must be at least 1, was " + maxPoints);
    }

    /** What a build came to. */
    private sealed interface Build {
        /** Another worker holds this tenant and metric's build. */
        record Busy() implements Build {}
        /** Nothing to build: the metric is gone, invalid or no longer materialised. */
        record Gone() implements Build {}
        /** Nothing to build: this snapshot has no obligation, another worker served it. */
        record Served() implements Build {}
        /** Written, not yet current: its generation, the obligation it answers, the version and entity it was built from. */
        record Built(long generation, Due answers, int version, String entity) implements Build {}
    }

    /** A check that only fails after a write of the publish: thrown to roll the publish back whole. No stack trace. */
    private static final class Refused extends RuntimeException {
        Refused() {
            super(null, null, false, false);
        }
    }

    /** The watchdog cancelled the build for a DDL waiting behind it. No cause, no stack trace: an expected ending. */
    private static final class Preempted extends RuntimeException {
        Preempted() {
            super(null, null, false, false);
        }
    }

    /** The compute view the build locks is gone: the metric is gone. No cause, no stack trace: an expected ending. */
    private static final class Vanished extends RuntimeException {
        Vanished() {
            super(null, null, false, false);
        }
    }

    /** Past the cap: the build fails by the cap's name, never a value. */
    private static final class TooManyPoints extends RuntimeException {
        TooManyPoints(int max) {
            super("the metric has more than " + max + " groups", null, false, false);
        }
    }

    /**
     * Builds then publishes {@code due}, and ends its obligation as the outcome says. {@code SKIPPED} when another
     * worker holds this tenant and metric's build: nothing is done, and the obligation stays as it is (neither ended
     * nor backed off), due for whichever worker comes next. The obligation ended is the one the build read, whose token
     * is {@code due}'s or newer; one the build no longer finds was served by another worker, and ends nothing.
     */
    public MaterializeOutcome materialize(Due due) {
        // the obligation as the build's snapshot reads it, once read: a failure ends that one, not an older claim
        AtomicReference<Due> answers = new AtomicReference<>(due);
        Build build;
        try {
            build = Jdbc.transaction(defaultDs, "MetricMaterializer.build", (Connection c) -> build(c, due, answers));
        } catch (Preempted e) {
            return ended(answers.get(), MaterializeOutcome.DDL_PREEMPTED, null, null);
        } catch (Vanished e) {
            return ended(answers.get(), MaterializeOutcome.SUPERSEDED, null, null);
        } catch (TooManyPoints e) {
            return ended(answers.get(), MaterializeOutcome.ERROR, e.getMessage(), null);
        } catch (RuntimeException e) {
            if (QUERY_CANCELED.equals(Jdbc.sqlStateOf(e)))
                return ended(answers.get(), MaterializeOutcome.TIMEOUT, null, null);
            return ended(answers.get(), MaterializeOutcome.ERROR, Jdbc.failureText("MetricMaterializer.build", e), e);
        }
        return switch (build) {
            case Build.Busy busy -> {
                LOG.debugf("metric %s tenant %d: skipped, another worker builds it", due.metric(), due.tenant());
                count(MaterializeOutcome.SKIPPED);
                yield MaterializeOutcome.SKIPPED;
            }
            case Build.Served served -> {
                LOG.infof("metric %s tenant %d: superseded, already served", due.metric(), due.tenant());
                count(MaterializeOutcome.SUPERSEDED);
                yield MaterializeOutcome.SUPERSEDED;
            }
            case Build.Gone gone -> ended(answers.get(), MaterializeOutcome.SUPERSEDED, null, null);
            case Build.Built built -> publish(built.answers(), built);
        };
    }

    /**
     * Step 2, then the obligation's ending, outside the try: once the publish has committed, a failure to end the
     * obligation leaves what was published current and the obligation due, never discards it.
     */
    private MaterializeOutcome publish(Due due, Build.Built built) {
        boolean published;
        try {
            hook(Stage.BETWEEN_BUILD_AND_PUBLISH, null);
            published = Jdbc.transaction(defaultDs, "MetricMaterializer.publish", (Connection c) -> publish(c, due, built));
        } catch (Refused refused) {
            discard(due, built.generation());
            published = false;
        } catch (RuntimeException e) {
            discard(due, built.generation());
            return ended(due, MaterializeOutcome.ERROR, Jdbc.failureText("MetricMaterializer.publish", e), e);
        }
        MaterializeOutcome outcome = ended(due, published ? MaterializeOutcome.PUBLISHED : MaterializeOutcome.SUPERSEDED,
            null, null);
        recheck(due, built);
        return outcome;
    }

    /** {@link MetricRefreshStore#recheck}, once the obligation has ended; a failure leaves it to the sweep. */
    private void recheck(Due due, Build.Built built) {
        try {
            refreshes.recheck(due.tenant(), due.metric(), built.entity(), built.version());
        } catch (RuntimeException e) {
            LOG.warnf("metric %s tenant %d: no recheck after the build; the sweep will find it: %s", due.metric(),
                due.tenant(), Jdbc.failureText("MetricMaterializer.recheck", e));
        }
    }

    /**
     * Step 1, in its own transaction: the generation and its points, or why there are none. Until the lock, utility
     * statements only ({@code SET}, {@code LOCK}), which take no snapshot: PostgreSQL takes a {@code REPEATABLE READ}
     * transaction's snapshot at its first query, so the snapshot starts once everything the build reads is locked.
     */
    private Build build(Connection c, Due due, AtomicReference<Due> answers) throws Exception {
        Jdbc.repeatableRead(c);
        TenantRlsScope.applyToOwnTransaction(c, due.tenant());
        try (Statement st = c.createStatement()) {
            st.execute("SET LOCAL statement_timeout = '" + timeout.toMillis() + "ms'");
            // the text a group key is written as, and a float's digits: pinned, never the session's
            st.execute("SET LOCAL DateStyle = 'ISO, YMD'; SET LOCAL extra_float_digits = 3");
        }
        try {
            Jdbc.update(c, "MetricMaterializer.build view lock lock_timeout",
                "SET LOCAL lock_timeout = '" + LOCK_WAIT.toMillis() + "ms'", ps -> {});
            MetricReader.lockShared(c, "MetricMaterializer.build view lock",
                MetricCompiler.computeViewName(due.metric()));
            Jdbc.update(c, "MetricMaterializer.build view lock lock_timeout reset", "SET LOCAL lock_timeout = 0",
                ps -> {});
        } catch (RuntimeException e) {
            // the compute view the build locks is gone, and the metric with it
            if (MetricReader.UNDEFINED_TABLE.equals(Jdbc.sqlStateOf(e))) throw new Vanished();
            if (LOCK_NOT_AVAILABLE.equals(Jdbc.sqlStateOf(e))) throw new Preempted();
            throw e;
        }
        // the execution's own name, for this transaction only: the watchdog cancels nothing else. A function call, so
        // the snapshot starts here, after the lock
        String token = "lumnik-metric-build:" + UUID.randomUUID();
        Jdbc.queryOne(c, "MetricMaterializer.build name", "SELECT set_config('application_name', ?, true)",
            ps -> ps.setString(1, token), rs -> true);
        record Backend(long pid, OffsetDateTime start) {}
        Backend backend = Jdbc.queryOne(c, "MetricMaterializer.build backend", "SELECT pid, backend_start FROM "
            + "pg_stat_activity WHERE pid = pg_backend_pid()", ps -> {},
            rs -> new Backend(rs.getLong(1), rs.getObject(2, OffsetDateTime.class))).orElseThrow();
        // the rest under the watchdog, closed (joined) before the transaction ends and the connection goes back
        try (BuildWatchdog.Watch watch = watchdog.watch(backend.pid(), backend.start(), token)) {
            try {
                return locked(c, due, answers);
            } catch (Exception e) {
                watch.close(); // once joined, a cancellation it sent is known
                if (watch.cancelled() && QUERY_CANCELED.equals(Jdbc.sqlStateOf(e))) throw new Preempted();
                throw e;
            }
        }
    }

    /**
     * Step 1 once locked, in its snapshot: the obligation, the manifest, both watermarks ({@link MetricFreshness#live}:
     * {@link MetricWatermark}, then {@link MetricMutations}), then the writes.
     */
    private Build locked(Connection c, Due due, AtomicReference<Due> answers) throws Exception {
        // metric-build:<tenant>:<metric>, held to the commit
        if (!Jdbc.tryAdvisoryXactLock(c, "MetricMaterializer.build lock", "metric-build:" + due.tenant() + ":"
            + due.metric())) return new Build.Busy();
        // the obligation as this snapshot reads it (RLS: the tenant's own): its token is due's or newer
        record Owed(long seq, UUID run) {}
        Optional<Owed> owed = Jdbc.queryOne(c, "MetricMaterializer.build obligation", "SELECT request_seq, "
            + "triggering_run_id FROM core.metric_refresh WHERE tenant_id = ? AND metric = ?", ps -> {
                ps.setLong(1, due.tenant());
                ps.setString(2, due.metric());
            }, rs -> new Owed(rs.getLong(1), rs.getObject(2, UUID.class)));
        if (owed.isEmpty()) return new Build.Served();
        Due answering = new Due(due.tenant(), due.metric(), owed.get().seq(), due.definitionVersion(), due.attempts());
        answers.set(answering);
        record Stored(String entity, String yaml, int version, UUID id, Long owner) {}
        Optional<Stored> stored = Jdbc.queryOne(c, "MetricMaterializer.build manifest",
            "SELECT entity, yaml_text, definition_version, id, owner_tenant_id FROM core.metric_manifest "
            + "WHERE name = ? AND status = 'valid' AND materialize", ps -> ps.setString(1, due.metric()),
            rs -> new Stored(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getObject(4, UUID.class),
                rs.getObject(5, Long.class)));
        if (stored.isEmpty()) return new Build.Gone();
        MetricManifest m = MetricManifestParser.INSTANCE.parse(stored.get().yaml());
        EntityManifest entity = compiler.entityOf(c, due.tenant(), stored.get().entity());
        // in the metric's owner's units, as its apply read them (#2541): a shared metric reads the catalogue
        MetricValidator.Validated v = MetricValidator.validate(m, MetricViewCompiler.columnsOf(c, entity,
            UnitsStore.vocabulary(c, stored.get().owner())));
        hook(Stage.BUILD, c);
        Live live = MetricFreshness.live(c, due.tenant(), stored.get().entity()).orElseThrow();
        Coverage coverage = coverage(c, due, v, stored.get().entity());
        int version = stored.get().version();
        long generation = write(c, answering, stored.get().id(), v, version, live.watermark(), live.mutations(),
            coverage, owed.get().run());
        return new Build.Built(generation, answering, version, stored.get().entity());
    }

    /**
     * The grains whose completion owes a build: every {@code over_time} period, per {@code periods} entry the day
     * ({@code to_date}) or the entry's period ({@code complete}), and per {@code open: coverage} duration (#2330) a
     * measure or the {@code where} reads ({@link MetricCompiler#durationsRead}) the day of its {@code from}: an open
     * line grows by a day each local midnight, never within one. A metric with one is cut at a coverage, which moves
     * its result with no content changing: Lux reads it as {@link MetricCoverage#owes} judges it (#2643), and a vital
     * refuses each of these for now ({@code VitalFit}).
     */
    private static List<Grain> rebuildGrains(MetricValidator.Validated v) {
        MetricManifest m = v.m();
        List<Grain> grains = new ArrayList<>(m.overTime().entries().values().stream().map(OverTime.Entry::period).toList());
        for (Periods.Entry e : m.periods().entries().values())
            grains.add(switch (e.compare()) {
                case TO_DATE -> new Grain("day", e.on());
                case COMPLETE -> new Grain(e.period(), e.on());
            });
        for (String name : MetricCompiler.durationsRead(v, m.measures().keySet())) {
            Durations.Duration d = m.durations().entries().get(name);
            if (d.open() == Durations.Open.COVERAGE) grains.add(new Grain("day", d.from()));
        }
        return grains;
    }

    /**
     * An {@code over_time} or {@code periods} metric's coverage (#2248, #2304): its sources' as walked, never older than
     * the current generation's when the participants are the same ({@link MetricCoverage#floor}); null for a metric
     * without over_time or periods. Set for this transaction only ({@link OverTimeSql#SETTING}, bound), where its
     * compute view reads it; the published view never does.
     */
    private static Coverage coverage(Connection c, Due due, MetricValidator.Validated v, String entity) {
        if (rebuildGrains(v).isEmpty()) return null;   // nothing grows with the coverage: cut at none
        Coverage current = Jdbc.queryOne(c, "MetricMaterializer.build coverage", "SELECT coverage_as_of, "
            + "coverage_fingerprint FROM core.metric_generation WHERE tenant_id = ? AND metric = ? AND current "
            + "AND coverage_fingerprint IS NOT NULL", ps -> {
                ps.setLong(1, due.tenant());
                ps.setString(2, due.metric());
            }, rs -> new Coverage(Jdbc.instant(rs, 1), rs.getString(2), false)).orElse(null);
        Coverage coverage = MetricCoverage.floor(MetricCoverage.walk(c, due.tenant(), entity), current);
        Jdbc.queryOne(c, "MetricMaterializer.build coverage setting", "SELECT set_config(?, ?, true)", ps -> {
            ps.setString(1, OverTimeSql.SETTING);
            ps.setString(2, coverage.asOf() == null ? "" : coverage.asOf().toString());
        }, rs -> true);
        return coverage;
    }

    /**
     * The generation ({@code current = false}) of the manifest row {@code metricId}, the one the build read, with the
     * coverage it is cut at when it has one, then its points in one {@code INSERT … SELECT}: the generation's id.
     */
    private long write(Connection c, Due due, UUID metricId, MetricValidator.Validated v, int version,
                       Watermark watermark, Digest mutations, Coverage coverage, UUID triggeringRun) throws Exception {
        Instant rebuildAt = coverage == null ? null : MetricCoverage.rebuildAt(coverage.asOf(),
            rebuildGrains(v), ZoneId.of(v.e().zone()));
        long generation = Jdbc.queryOne(c, "MetricMaterializer.build generation",
            "INSERT INTO core.metric_generation (tenant_id, metric, metric_id, definition_version, request_seq, "
            + "triggering_run_id, watermark, mutations, as_of, as_of_held_by, computed_at, points, coverage_as_of, "
            + "coverage_fingerprint, coverage_rebuild_at) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?::jsonb, "
            + "now(), 0, ?, ?, ?) RETURNING id",
            ps -> {
                ps.setLong(1, due.tenant());
                ps.setString(2, due.metric());
                ps.setObject(3, metricId);
                ps.setInt(4, version);
                ps.setLong(5, due.requestSeq());
                ps.setObject(6, triggeringRun);
                ps.setString(7, watermark.json());
                ps.setString(8, mutations.json());
                ps.setTimestamp(9, watermark.asOf() == null ? null : Timestamp.from(watermark.asOf()));
                ps.setString(10, HeldByNames.stored(watermark.heldBy()));   // #2400: decided with the date
                ps.setTimestamp(11, coverage == null || coverage.asOf() == null ? null : Timestamp.from(coverage.asOf()));
                ps.setString(12, coverage == null ? null : coverage.fingerprint());
                ps.setTimestamp(13, rebuildAt == null ? null : Timestamp.from(rebuildAt));
            }, rs -> rs.getLong(1)).orElseThrow();
        hook(Stage.WATCHED, c);
        // one row past the cap is enough to know it is passed: no more is computed, none is loaded
        Map<String, String> types = EntityViewCompiler.columnTypesOf(c, MetricCompiler.computeViewName(v.m().name()));
        int points = Jdbc.update(c, "MetricMaterializer.build points", MetricCompiler.pointsInsert(v, types) + " LIMIT ?", ps -> {
            ps.setLong(1, generation);
            ps.setLong(2, due.tenant());
            ps.setLong(3, maxPoints + 1L);
        });
        if (points > maxPoints) throw new TooManyPoints(maxPoints);
        ObjectNode windows = windows(c, v, coverage);
        String leftOut = LeftOut.stored(LeftOut.count(c, due.tenant(), v));   // #2720: in the points' own snapshot
        Jdbc.update(c, "MetricMaterializer.build count", "UPDATE core.metric_generation SET points = ?, joinable = true, "
            + "span_asked = md5(watermark::text), "
            + "windows = ?::jsonb, left_out = ?::jsonb WHERE id = ?", ps -> {
                ps.setInt(1, points);
                ps.setString(2, windows == null ? null : windows.toString());
                ps.setString(3, leftOut);
                ps.setLong(4, generation);
            });
        return generation;
    }

    /**
     * Each {@code periods} entry's window, by entry name in declared order, at the coverage the build set for this
     * transaction ({@link #coverage}): from {@link PeriodsSql#bounds} alone, never from a point, so a result with no
     * group has its windows. Null for a metric without {@code periods} or without a coverage.
     */
    private static ObjectNode windows(Connection c, MetricValidator.Validated v, Coverage coverage) {
        if (v.m().periods().entries().isEmpty() || coverage == null || coverage.asOf() == null) return null;
        ObjectNode windows = JsonNodeFactory.instance.objectNode();
        v.m().periods().entries().forEach((name, e) -> windows.set(name, Jdbc.queryOne(c, "MetricMaterializer.build window",
            PeriodsSql.bounds(e, v.e().zone()), ps -> {}, rs -> new PeriodWindow(rs.getObject(2, LocalDate.class),
                rs.getObject(3, LocalDate.class), rs.getObject(4, LocalDate.class), rs.getObject(5, LocalDate.class),
                rs.getInt(6), Jdbc.instant(rs, 1)).json()).orElseThrow()));
        return windows;
    }

    /**
     * The compare-and-set; false when it refused, the built generation then deleted. Under the publish lock, which a
     * {@link MetricRefreshStore#withdraw} takes too: two publishes never both pass the checks before either sets
     * current, and a withdrawal never demotes around a swap. Three checks: the manifest as built, no current generation
     * at {@code >= S}, and no withdrawal floor above {@code S}. The floor is read from the pending obligation only: a
     * served one (its row deleted) was served by a publish at or above its floor, which is current, or was withdrawn
     * since and wrote a pending obligation of its own, so the {@code >= S} check already covers it.
     */
    private boolean publish(Connection c, Due due, Build.Built built) throws Exception {
        TenantRlsScope.applyToOwnTransaction(c, due.tenant());
        EntityDefinitionLock.shared(c, built.entity());
        MetricDefinitionLock.shared(c, due.metric());
        MetricRefreshStore.lockPublish(c, due.tenant(), due.metric());
        boolean unchanged = Jdbc.exists(c, "MetricMaterializer.publish manifest", "SELECT 1 FROM core.metric_manifest "
            + "WHERE name = ? AND definition_version = ? AND status = 'valid' AND materialize", ps -> {
                ps.setString(1, due.metric());
                ps.setInt(2, built.version());
            });
        boolean newer = Jdbc.exists(c, "MetricMaterializer.publish newer", "SELECT 1 FROM core.metric_generation "
            + "WHERE tenant_id = ? AND metric = ? AND current AND request_seq >= ?", ps -> {
                ps.setLong(1, due.tenant());
                ps.setString(2, due.metric());
                ps.setLong(3, due.requestSeq());
            });
        boolean withdrawn = Jdbc.exists(c, "MetricMaterializer.publish floor", "SELECT 1 FROM core.metric_refresh "
            + "WHERE tenant_id = ? AND metric = ? AND withdrawn_seq > ?", ps -> {
                ps.setLong(1, due.tenant());
                ps.setString(2, due.metric());
                ps.setLong(3, due.requestSeq());
            });
        if (!unchanged || newer || withdrawn) {
            deleteGeneration(c, built.generation());
            return false;
        }
        hook(Stage.PUBLISH, c);
        // two statements, in this order: one swapping both could trip the partial unique index, depending on row order
        Jdbc.update(c, "MetricMaterializer.publish demote", "UPDATE core.metric_generation SET current = false "
            + "WHERE tenant_id = ? AND metric = ? AND current", ps -> {
                ps.setLong(1, due.tenant());
                ps.setString(2, due.metric());
            });
        // its row went meanwhile: roll back the demotion with it, the current generation keeps serving. The promote
        // returns what the event says of the generation
        String event = Jdbc.queryOne(c, "MetricMaterializer.publish promote", "UPDATE core.metric_generation "
            + "SET current = true WHERE id = ? RETURNING definition_version, as_of, computed_at",
            ps -> ps.setLong(1, built.generation()), rs -> MetricPublishedEvent.payload(due.metric(), built.generation(),
                rs.getInt(1), Jdbc.instant(rs, 2), Jdbc.instant(rs, 3))).orElseThrow(Refused::new);
        MetricPublishedEvent.write(c, due.tenant(), due.metric(), built.generation(), event);
        // no history yet: the demoted one goes, and any other no publish will ever serve (a withdrawn one, a build
        // whose publish failed, a second build of this token). A build of a newer token keeps its row: its publish decides.
        Jdbc.update(c, "MetricMaterializer.publish older", "DELETE FROM core.metric_generation "
            + "WHERE tenant_id = ? AND metric = ? AND NOT current AND request_seq <= ? AND id <> ?", ps -> {
                ps.setLong(1, due.tenant());
                ps.setString(2, due.metric());
                ps.setLong(3, due.requestSeq());
                ps.setLong(4, built.generation());
            });
        return true;
    }

    /**
     * A publish that failed or was rolled back leaves its built generation behind: deleted on a transaction of its own,
     * best effort, and never while current.
     */
    private void discard(Due due, long generation) {
        try {
            Jdbc.transaction(defaultDs, "MetricMaterializer.discard", c -> {
                TenantRlsScope.applyToOwnTransaction(c, due.tenant());
                deleteGeneration(c, generation);
            });
        } catch (RuntimeException e) {
            // the next publish deletes it; the generation is not current, no reader sees it
            LOG.warnf(e, "metric %s tenant %d: the unpublished generation %d stays until the next publish", due.metric(),
                due.tenant(), generation);
        }
    }

    /** Deletes a generation that was never made current: one that is (a publish that did commit) stays. */
    private static void deleteGeneration(Connection c, long generation) {
        Jdbc.update(c, "MetricMaterializer.delete generation", "DELETE FROM core.metric_generation "
            + "WHERE id = ? AND NOT current", ps -> ps.setLong(1, generation));
    }

    /**
     * Ends the obligation, then logs one line and counts. {@code detail} is the {@code last_error} of a failure that
     * brings one, logged as a warning with {@code cause}'s stack; without one, the ending records what
     * {@link MaterializeOutcome#errorWithoutDetail} says and logs an info line. The {@code last_error} is what
     * {@code lm metric get} shows, so it is in words ({@link Jdbc#forReader}, #2464); the log keeps the code label.
     */
    private MaterializeOutcome ended(Due due, MaterializeOutcome outcome, String detail, Throwable cause) {
        refreshes.ended(due.tenant(), due.metric(), due.requestSeq(), due.definitionVersion(), outcome,
            detail != null ? Jdbc.forReader(detail) : outcome.errorWithoutDetail());
        String name = outcome.name().toLowerCase(Locale.ROOT);
        if (detail == null) LOG.infof("metric %s tenant %d: %s", due.metric(), due.tenant(), name);
        else LOG.warnf(cause, "metric %s tenant %d: %s (%s)", due.metric(), due.tenant(), name, detail);
        count(outcome);
        return outcome;
    }

    private void count(MaterializeOutcome outcome) {
        registry.counter("lumnik_metric_materialize_total", "outcome", outcome.name().toLowerCase(Locale.ROOT))
            .increment();
    }

    private void hook(Stage stage, Connection c) {
        Jdbc.TxBody hook = hooks.get(stage);
        if (hook == null) return;
        try {
            hook.run(c);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Runs {@code hook} at {@code stage} from now on; {@code null} removes it. */
    void hookForTest(Stage stage, Jdbc.TxBody hook) {
        if (hook == null) hooks.remove(stage);
        else hooks.put(stage, hook);
    }
}

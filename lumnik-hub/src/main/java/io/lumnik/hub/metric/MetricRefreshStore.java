package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityDefinitionLock;
import io.lumnik.hub.metric.MetricFreshness.Live;
import io.lumnik.hub.metric.MetricFreshness.Verdict;
import io.lumnik.hub.metric.MetricWatermark.Reads;
import io.lumnik.hub.process.MetricJoinWatch;
import io.lumnik.hub.process.watch.ProcessWatchStore;
import io.lumnik.hub.run.Backoff;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.tenant.PausedTenants;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The durable refresh obligations of materialised metrics (#2156): one {@code core.metric_refresh} row per tenant and
 * metric, bumped by each event that makes the metric stale, and the universe of tenants an apply writes them for. The
 * writes that take a connection run on the caller's (an apply's admin transaction, or a tenant-bound one: the
 * tenant is always written explicitly); the worker's reads and its {@link #ended} run on the admin pool.
 * The clock is the database's {@code now()}, so a retry's delay is one statement, tested with a tolerance.
 */
@ApplicationScoped
public class MetricRefreshStore {

    /** A build a DDL preempted is retried after this many seconds, its attempts untouched. */
    static final int PREEMPTED_RETRY_SECONDS = 30;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject DeploymentTenancy tenancy;

    /**
     * {@code metric-publish:<tenant>:<metric>}, the transaction-scoped advisory lock a publish and a {@link #withdraw}
     * take exclusively, so the one never interleaves with the other: one key for both, built here only.
     */
    private static String publishKey(long tenant, String metric) {
        return "metric-publish:" + tenant + ":" + metric;
    }

    /** Takes {@link #publishKey}'s lock until {@code c}'s transaction ends; the last lock a path takes. */
    static void lockPublish(Connection c, long tenant, String metric) {
        Jdbc.advisoryXactLock(c, "MetricRefreshStore.lockPublish", publishKey(tenant, metric));
    }

    /** A due obligation: what the worker claims. */
    public record Due(long tenant, String metric, long requestSeq, int definitionVersion, int attempts) {}

    /**
     * The upsert of an event that made the metric stale for {@code tenant}: a fresh order token from the global
     * sequence (never reused, even after the row was deleted), the latest definition version and reason, due now.
     * {@code requested_at} is when the metric first became stale and is kept while the row is pending. The reasons:
     * {@code run}, {@code apply}, {@code resolution}, {@code purge}, {@code sweep}, and {@code recheck}, which
     * {@link #recheck} writes for a build whose snapshot missed a run's end (#2170).
     * On a tenant-bound {@code default} connection the tenant must be the bound one (RLS refuses another with 42501):
     * a shared metric's universe is written on the admin connection only.
     */
    public void request(Connection c, long tenant, String metric, int definitionVersion, String reason,
        UUID triggeringRun) {
        insert(c, "MetricRefreshStore.request", tenant, metric, definitionVersion, reason, triggeringRun,
            "UPDATE SET request_seq = EXCLUDED.request_seq, definition_version = EXCLUDED.definition_version, "
            + "reason = EXCLUDED.reason, triggering_run_id = EXCLUDED.triggering_run_id, "
            + "next_attempt_at = EXCLUDED.next_attempt_at");
    }

    /**
     * #2897: the next try of {@code metric}'s failed computation is asked now, as {@link #request} asks it, when {@code run}
     * changed one of {@code tables}: what it fails on may be corrected. A run that changed none of them would fail on the
     * same rows; a build not tried yet reads the new ones by itself. One that ran out of time keeps its back-off: it is the
     * metric that is heavy, and each run would hold the one worker again. One statement, so that a try that ends meanwhile
     * is judged as it ended: PostgreSQL reads the condition again on the row it waited for.
     */
    void retryNowIfChangedBy(Connection c, long tenant, String metric, int definitionVersion, UUID run, Set<String> tables) {
        Jdbc.update(c, "MetricRefreshStore.retryNowIfChangedBy", "UPDATE core.metric_refresh f SET "
            + "request_seq = nextval('core.metric_request_seq'), definition_version = ?, reason = 'run', triggering_run_id = ?, "
            + "next_attempt_at = now() WHERE f.tenant_id = ? AND f.metric = ? AND f.attempts > 0 "
            + "AND f.last_error IS DISTINCT FROM ? AND EXISTS (SELECT 1 FROM connector.run_table_mutation m WHERE m.run_id = ? "
            + "AND m.tenant_id = f.tenant_id AND m.table_schema || '.' || m.table_name = ANY (?::text[]))", ps -> {
                ps.setInt(1, definitionVersion);
                ps.setObject(2, run);
                ps.setLong(3, tenant);
                ps.setString(4, metric);
                ps.setString(5, MaterializeOutcome.TIMEOUT.errorWithoutDetail());
                ps.setObject(6, run);
                ps.setArray(7, ps.getConnection().createArrayOf("text", tables.toArray()));
            });
    }

    /**
     * {@link #request}, with no run, but only when no obligation is pending: one another path committed meanwhile
     * keeps its token and its cause, and is built from a snapshot taken after the caller's judge. Used by the
     * recheck (#2170) and the sweep (#2172).
     */
    void requestUnlessPending(Connection c, long tenant, String metric, int definitionVersion, String reason) {
        insert(c, "MetricRefreshStore.requestUnlessPending", tenant, metric, definitionVersion, reason, null, "NOTHING");
    }

    /** One obligation's insert, then {@code ON CONFLICT … DO <onConflict>}: the one column list of both writes. */
    private static void insert(Connection c, String label, long tenant, String metric, int definitionVersion,
                               String reason, UUID triggeringRun, String onConflict) {
        Jdbc.update(c, label, "INSERT INTO core.metric_refresh (tenant_id, metric, request_seq, definition_version, "
            + "reason, triggering_run_id, requested_at, next_attempt_at) "
            + "VALUES (?, ?, nextval('core.metric_request_seq'), ?, ?, ?, now(), now()) "
            + "ON CONFLICT (tenant_id, metric) DO " + onConflict,
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
                ps.setInt(3, definitionVersion);
                ps.setString(4, reason);
                ps.setObject(5, triggeringRun);
            });
    }

    /**
     * {@link #request} for every tenant of the metric's {@link #universe}. A shared metric's tenants are enumerated
     * under {@link DeploymentTenancy#hold}: a tenant being created is either counted here or created after, and the
     * sweep catches the latter.
     */
    public void requestUniverse(Connection c, String metric, Long owner, int definitionVersion, String reason) {
        if (owner != null) {
            for (long tenant : universe(c, owner)) request(c, tenant, metric, definitionVersion, reason, null);
            return;
        }
        try (DeploymentTenancy.Verdict hold = tenancy.hold()) {
            for (long tenant : universe(c, null)) request(c, tenant, metric, definitionVersion, reason, null);
        }
    }

    // --- the universe: one rule, read from either side. universe() lists the tenants of a metric, READS_UNIVERSE
    // selects the metrics of a tenant; MetricRefreshStoreIT holds the two equal. A change to one is a change to both.

    /**
     * The tenants that get a generation for a metric: its owner, or for a shared one (owner {@code null}) every tenant
     * but the hub's own {@code hubadmin}, which reads nothing of a customer's. A paused tenant is one of them (#2869): it
     * keeps its results and what it is owed, and {@link #due} builds nothing for it meanwhile.
     */
    public List<Long> universe(Connection c, Long owner) {
        if (owner != null) return List.of(owner);
        return Jdbc.query(c, "MetricRefreshStore.universe",
            "SELECT id FROM identity.tenant WHERE id <> ? ORDER BY id",
            ps -> ps.setLong(1, DeploymentTenancy.HUBADMIN_TENANT), rs -> rs.getLong(1));
    }

    /**
     * {@link #universe}'s rule as a filter on {@code core.metric_manifest}, for one tenant ({@link #bindUniverse}): its
     * own metrics, and the shared ones unless it is the hub's own.
     */
    private static final String READS_UNIVERSE = "(owner_tenant_id = ? OR (owner_tenant_id IS NULL AND ? <> "
        + DeploymentTenancy.HUBADMIN_TENANT + "))";

    /** Binds {@link #READS_UNIVERSE}'s two parameters, the first two of the statement. */
    private static void bindUniverse(PreparedStatement ps, long tenant) throws SQLException {
        ps.setLong(1, tenant);
        ps.setLong(2, tenant);
    }

    /**
     * Drops the generations (their points cascade) and the obligations of {@code metric}, every tenant's: for an
     * invalidation and for {@code materialize: false}, where the metric's row stays. A delete is the foreign keys'
     * cascade.
     */
    public void forget(Connection c, String metric) {
        Jdbc.update(c, "MetricRefreshStore.forget generations", "DELETE FROM core.metric_generation WHERE metric = ?",
            ps -> ps.setString(1, metric));
        Jdbc.update(c, "MetricRefreshStore.forget obligations", "DELETE FROM core.metric_refresh WHERE metric = ?",
            ps -> ps.setString(1, metric));
        MetricJoinWatch.forgetMetric(c, metric);
        // nothing is published: the Processes watching it are rechecked, and suspended if they no longer fit (#2212)
        ProcessWatchStore.recheckWatchersOf(c, metric);
    }

    /** Whether a tenant outside {@code universe} still has a generation or an obligation of {@code metric}. */
    public boolean anyOutside(Connection c, String metric, List<Long> universe) {
        return Jdbc.exists(c, "MetricRefreshStore.anyOutside", "SELECT 1 WHERE EXISTS (SELECT 1 FROM "
            + "core.metric_generation WHERE metric = ? AND tenant_id <> ALL (?::bigint[])) OR EXISTS (SELECT 1 FROM "
            + "core.metric_refresh WHERE metric = ? AND tenant_id <> ALL (?::bigint[]))", ps -> {
                Array tenants = ps.getConnection().createArrayOf("bigint", universe.toArray());
                ps.setString(1, metric);
                ps.setArray(2, tenants);
                ps.setString(3, metric);
                ps.setArray(4, tenants);
            });
    }

    /**
     * {@link #forget}, but only for the tenants outside {@code universe}: a tenant that left it (the metric changed
     * owner) keeps no generation and no obligation.
     */
    public void forgetOutside(Connection c, String metric, List<Long> universe) {
        Jdbc.update(c, "MetricRefreshStore.forgetOutside generations", "DELETE FROM core.metric_generation "
            + "WHERE metric = ? AND tenant_id <> ALL (?::bigint[])", ps -> {
                ps.setString(1, metric);
                ps.setArray(2, ps.getConnection().createArrayOf("bigint", universe.toArray()));
            });
        Jdbc.update(c, "MetricRefreshStore.forgetOutside obligations", "DELETE FROM core.metric_refresh "
            + "WHERE metric = ? AND tenant_id <> ALL (?::bigint[])", ps -> {
                ps.setString(1, metric);
                ps.setArray(2, ps.getConnection().createArrayOf("bigint", universe.toArray()));
            });
        ProcessWatchStore.recheckWatchersOf(c, metric);   // as forget: a tenant that left reads the metric no more
    }

    /**
     * The tenant's current generation no longer serves (computing, honestly), and a build is owed. Under the publish
     * lock ({@link #lockPublish}), so no publish swaps generations around the demotion, and the token this request draws
     * becomes the obligation's floor ({@code withdrawn_seq}, never lowered): a generation built from a snapshot taken
     * before the withdrawal answers an older token, and its publish refuses it. Takes the lock last: a caller holding
     * the entity's or the metric's definition lock takes it before calling. Meant for the caller's transaction: in
     * autocommit, the lock would end with its own statement.
     */
    public void withdraw(Connection c, long tenant, String metric, int definitionVersion, String reason) {
        lockPublish(c, tenant, metric);
        Jdbc.update(c, "MetricRefreshStore.withdraw", "UPDATE core.metric_generation SET current = false "
            + "WHERE tenant_id = ? AND metric = ? AND current", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            });
        request(c, tenant, metric, definitionVersion, reason, null);
        // the row this transaction just wrote, locked by it: its request_seq is the token drawn above
        Jdbc.update(c, "MetricRefreshStore.withdraw floor", "UPDATE core.metric_refresh "
            + "SET withdrawn_seq = greatest(coalesce(withdrawn_seq, 0), request_seq) WHERE tenant_id = ? AND metric = ?",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            });
    }

    /**
     * A materialised metric a tenant reads, with the definition version an obligation for it carries, its entity,
     * lower-case, and its owner, null when it is shared.
     */
    public record Materialised(String metric, int definitionVersion, String entity, Long owner) {}

    /**
     * The {@code materialize}d, {@code valid} metrics of {@code tenant}'s universe (its own, or shared) whose entity reads
     * one of {@code tables} ({@code schema.table}, unquoted, as {@code ConnectorRunCompleted.tablesWritten} spells them;
     * {@code null} = every one), in name order. The entity's tables are {@link MetricWatermark#reads}, the build's own
     * list (through another entity's view included), read on {@code c}, compared in lower case: a manifest spells a
     * table as its author wrote it, the writer's event as created.
     */
    public List<Materialised> materialisedOver(Connection c, long tenant, Set<String> tables) {
        if (tables == null) return over(c, tenant, (entity, reads) -> true);
        Set<String> wanted = tables.stream().map(t -> t.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        return over(c, tenant, (entity, reads) -> reads.get()
            .filter(r -> r.tables().stream().anyMatch(t -> wanted.contains(t.toLowerCase(Locale.ROOT)))).isPresent());
    }

    /**
     * The materialised metrics over {@code entity}, or over an entity that reads its view, for a tenant: a resolution
     * decision's.
     */
    public List<Materialised> materialisedOverEntity(Connection c, long tenant, String entity) {
        String reached = entity.toLowerCase(Locale.ROOT);
        return over(c, tenant, (own, reads) -> own.equals(reached)
            || reads.get().filter(r -> r.entities().contains(reached)).isPresent());
    }

    /** The materialised metrics computed over one of {@code entities}, lower-case, for a tenant. */
    public List<Materialised> materialisedOn(Connection c, long tenant, Set<String> entities) {
        return over(c, tenant, (entity, reads) -> entities.contains(entity));
    }

    /**
     * The materialised, valid metrics of {@code tenant}'s universe, in the order of their names' bytes (every path that
     * withdraws several takes their publish locks in it), that pass {@code test}: given the
     * metric's entity, lower-case, and its {@link MetricWatermark#reads}, read on {@code c} when asked, once per entity.
     */
    private List<Materialised> over(Connection c, long tenant,
                                    BiPredicate<String, Supplier<Optional<Reads>>> test) {
        record Over(String metric, String entity, int version, Long owner) {}
        Map<String, Optional<Reads>> reads = new HashMap<>();
        return Jdbc.query(c, "MetricRefreshStore.materialisedOver", "SELECT name, lower(entity), definition_version, owner_tenant_id "
            + "FROM core.metric_manifest WHERE materialize AND status = 'valid' AND " + READS_UNIVERSE
            + " ORDER BY name COLLATE \"C\"", ps -> bindUniverse(ps, tenant),
            rs -> new Over(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getObject(4, Long.class))).stream()
            .filter(o -> test.test(o.entity(),
                () -> reads.computeIfAbsent(o.entity(), e -> MetricWatermark.reads(c, tenant, e))))
            .map(o -> new Materialised(o.metric(), o.version(), o.entity(), o.owner())).toList();
    }

    /**
     * {@code decided} (a reader's snapshot) with what {@code tenant}'s obligation for {@code metric} says, read after
     * that snapshot's commit on the admin pool: a current generation with an obligation pending is refreshing; either
     * state gets the obligation's {@code requested_at} as {@code since} and its last error, the structural text stored as
     * it is. It informs, never decides: computing stays computing, and no obligation leaves {@code decided} as it was.
     */
    public Availability advise(long tenant, String metric, Availability decided) {
        record Pending(Instant since, String lastError) {}
        return Jdbc.queryOne(adminDs, "MetricRefreshStore.advise", "SELECT requested_at, last_error FROM "
            + "core.metric_refresh WHERE tenant_id = ? AND metric = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            }, rs -> new Pending(Jdbc.instant(rs, 1), rs.getString(2)))
            .map(p -> new Availability(decided.computing() ? Availability.State.COMPUTING : Availability.State.REFRESHING,
                decided.asOf(), decided.computedAt(), p.since(), p.lastError(), decided.coverageAsOf(), decided.windows(),
                decided.heldBy(), decided.generation(), decided.leftOut()))
            .orElse(decided);
    }

    /** The obligations whose time has come, the longest-waiting first; a paused tenant's wait (#2869). */
    public List<Due> due(int limit) {
        return Jdbc.query(adminDs, "MetricRefreshStore.due",
            "SELECT tenant_id, metric, request_seq, definition_version, attempts FROM core.metric_refresh "
            + "WHERE next_attempt_at <= now() AND " + PausedTenants.active("tenant_id")
            + " ORDER BY next_attempt_at, tenant_id, metric LIMIT ?",
            ps -> ps.setInt(1, limit),
            rs -> new Due(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5)));
    }

    /** A failed build backs off with {@link Backoff} (#2234): one literal, so the tenant guard reads it whole. */
    private static final String FAILED = ("UPDATE core.metric_refresh SET last_error = ?, next_attempt_at = %s, "
        + "attempts = attempts + 1 WHERE tenant_id = ? AND metric = ? AND ")
        .formatted(Backoff.nextAttemptAt("attempts"));

    /**
     * What became of a build that answered request {@code seq}. A publish or a supersession ends the obligation, but
     * only the one it answered: a newer request (a larger token) keeps its row. A preemption retries in
     * {@value #PREEMPTED_RETRY_SECONDS} s without counting. A timeout or an error counts an attempt, keeps
     * {@code error} (structural, never a value) and backs off 1 min, 2, 4 ... capped at 1 h. Each is guarded by
     * the token, so a late build never touches the row of a newer request. But one (#2897): a timeout says that the metric
     * is heavy, whatever its rows, so it holds for what a run asked again meanwhile, of the same {@code definitionVersion}
     * ({@link #retryNowIfChangedBy}). Else runs landing during each build would keep it building without a pause.
     */
    public void ended(long tenant, String metric, long seq, int definitionVersion, MaterializeOutcome outcome, String error) {
        switch (outcome) {
            case PUBLISHED, SUPERSEDED -> Jdbc.update(adminDs, "MetricRefreshStore.ended done",
                "DELETE FROM core.metric_refresh WHERE tenant_id = ? AND metric = ? AND request_seq = ?",
                ps -> bind(ps, tenant, metric, seq, 1));
            case DDL_PREEMPTED -> Jdbc.update(adminDs, "MetricRefreshStore.ended preempted",
                "UPDATE core.metric_refresh SET next_attempt_at = now() + make_interval(secs => ?) "
                + "WHERE tenant_id = ? AND metric = ? AND request_seq = ?", ps -> {
                    ps.setInt(1, PREEMPTED_RETRY_SECONDS);
                    bind(ps, tenant, metric, seq, 2);
                });
            case ERROR -> Jdbc.update(adminDs, "MetricRefreshStore.ended failed", FAILED + "request_seq = ?", ps -> {
                    ps.setString(1, error);
                    bind(ps, tenant, metric, seq, 2);
                });
            case TIMEOUT -> Jdbc.update(adminDs, "MetricRefreshStore.ended out of time", FAILED
                + "(request_seq = ? OR request_seq > ? AND reason = 'run' AND definition_version = ?)", ps -> {
                    ps.setString(1, error);
                    bind(ps, tenant, metric, seq, 2);
                    ps.setLong(5, seq);
                    ps.setInt(6, definitionVersion);
                });
            case SKIPPED -> {
                // another worker holds the build: its own ending is the one that counts
            }
        }
    }

    /**
     * {@link MetricFreshness#judge} taken again for {@code tenant} once a build of {@code metric} at
     * {@code definitionVersion} has ended its obligation (#2170; why, in {@link MetricMaterializer}'s Recheck): owed, a
     * {@code recheck} obligation with no run (the judge does not know which), through {@link #requestUnlessPending};
     * unchanged, the date moves. In its own admin transaction, under the entity's then the metric's definition lock,
     * shared (the order of every metric path), and only while the manifest is still valid, materialised, at that
     * version and in the tenant's universe: an apply, an invalidation or a {@code materialize: false} takes the
     * metric's lock exclusive before {@link #forget}, so it waits for this one and then drops what it wrote.
     */
    public void recheck(long tenant, String metric, String entity, int definitionVersion) {
        Jdbc.transaction(adminDs, "MetricRefreshStore.recheck", (Connection c) -> {
            EntityDefinitionLock.shared(c, entity);
            MetricDefinitionLock.shared(c, metric);
            if (!materialisedFor(c, tenant, metric, definitionVersion)) return;
            Optional<Live> live = MetricFreshness.live(c, tenant, entity);
            if (live.isPresent() && MetricFreshness.judge(c, tenant, metric, definitionVersion, live.get()) == Verdict.OWED)
                requestUnlessPending(c, tenant, metric, definitionVersion, "recheck");
        });
    }

    /** Whether {@code metric} is still valid and materialised at {@code definitionVersion}, in {@code tenant}'s universe. */
    private static boolean materialisedFor(Connection c, long tenant, String metric, int definitionVersion) {
        return Jdbc.exists(c, "MetricRefreshStore.materialisedFor", "SELECT 1 FROM core.metric_manifest WHERE "
            + READS_UNIVERSE + " AND name = ? AND definition_version = ? AND status = 'valid' AND materialize", ps -> {
                bindUniverse(ps, tenant);
                ps.setString(3, metric);
                ps.setInt(4, definitionVersion);
            });
    }

    private static void bind(PreparedStatement ps, long tenant, String metric, long seq, int from)
        throws SQLException {
        ps.setLong(from, tenant);
        ps.setString(from + 1, metric);
        ps.setLong(from + 2, seq);
    }
}

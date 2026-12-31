package io.lumnik.hub.export.run;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.export.ExportManifestStore;
import io.lumnik.hub.export.MetricRead;
import io.lumnik.hub.export.SnapshotStats;
import io.lumnik.hub.export.destination.PublishedArtifact;
import io.lumnik.hub.tenant.PausedTenants;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.hibernate.Session;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The {@code connector.export_run} delivery ledger (V54). Same posture as ExportManifestStore:
 * every method is {@code @Transactional(MANDATORY)} and runs on the request's own RLS-enforced
 * connection (Session.doReturningWork), so tenant isolation is a property of the connection and a
 * missing transaction fails loudly instead of reading back empty.
 *
 * <p>The ledger does not decide who may run; the database does. {@link #claim} is an INSERT that
 * its three unique indexes may turn into nothing ("already in flight", "occurrence already claimed
 * or delivered"; a delivered occurrence is also refused up front, the delivered index staying the
 * backstop), and {@link #complete}/{@link #fail} only move a row that is still {@code Running}, so a reaped
 * run's late completion cannot resurrect it (the connector-run {@code finalizeRun} rule).
 */
@ApplicationScoped
public class ExportRunLedger {

    private static final String QUEUED = ExportRunStatus.QUEUED.sqlValue();
    private static final String RUNNING = ExportRunStatus.RUNNING.sqlValue();
    private static final String COMPLETED = ExportRunStatus.COMPLETED.sqlValue();
    private static final String UNCHANGED = ExportRunStatus.UNCHANGED.sqlValue();

    private static final String COLUMNS =
        "id, export_name, scope, entity_name, destination_kind, trigger, triggered_by, occurrence, "
      + "attempt, retry_of, status, started_at, ended_at, row_count, byte_count, sha256, location, "
      + "version_id, etag, failure_code, failure_reason, event_id, doc_key, entry_seq, metric, generation, "
      + "same_as_run_id, (SELECT s.location FROM connector.export_run s WHERE s.id = export_run.same_as_run_id), "
      + "metrics_read::text, decisions";

    /**
     * Everything a run freezes at claim time; {@code cause} carries what its trigger needs. {@code decisions} says the
     * run sends the open decisions of its Export's Processes (#2294): it has no entity and no metric.
     */
    public record NewRun(long tenantId, UUID exportId, String exportName, String scope,
                         String entityName, String destinationKind, String manifestSha256,
                         RunCause cause, Long triggeredBy, Instant artifactTime, int attempt, UUID retryOf,
                         String destinationSha256, boolean decisions) {

        /** A run of an entity or of a metric. */
        public NewRun(long tenantId, UUID exportId, String exportName, String scope, String entityName,
                      String destinationKind, String manifestSha256, RunCause cause, Long triggeredBy,
                      Instant artifactTime, int attempt, UUID retryOf, String destinationSha256) {
            this(tenantId, exportId, exportName, scope, entityName, destinationKind, manifestSha256, cause, triggeredBy,
                artifactTime, attempt, retryOf, destinationSha256, false);
        }

        /** The shape before {@link RunCause} (#2233): {@code occurrence} non-null iff SCHEDULE. */
        public NewRun(long tenantId, UUID exportId, String exportName, String scope, String entityName,
                      String destinationKind, String manifestSha256, ExportTrigger trigger, Long triggeredBy,
                      Instant occurrence, Instant artifactTime, int attempt, UUID retryOf) {
            this(tenantId, exportId, exportName, scope, entityName, destinationKind, manifestSha256,
                RunCause.of(trigger, occurrence), triggeredBy, artifactTime, attempt, retryOf, null);
        }

        public ExportTrigger trigger() {
            return cause.trigger();
        }

        public Instant occurrence() {
            return RunCause.occurrenceOf(cause);
        }
    }

    /** The outcome of {@link #claim}: only {@link Claimed} means this caller now owns a run. */
    public sealed interface Claim permits Claimed, AlreadyRunning, OccurrenceTaken, Gone, Changed, Suspended {}

    public record Claimed(UUID runId) implements Claim {}

    /** Another run of this export is in flight; {@code runId} is that run. */
    public record AlreadyRunning(UUID runId) implements Claim {}

    /** This occurrence was already claimed at this attempt, or already delivered. */
    public record OccurrenceTaken() implements Claim {}

    /** The export was removed since the caller read it (#2394): nothing was claimed. */
    public record Gone() implements Claim {}

    /**
     * The export is not the one the caller read any more: removed and applied again (#2394), another id holds its name; or
     * its schedule was changed or removed (#2868), or its tenant paused (#2869), and the slot asked for is not owed.
     */
    public record Changed() implements Claim {}

    /** #2485: a unit moved under the Export, {@code cause} says which; nothing runs it until it is applied again. */
    public record Suspended(String cause) implements Claim {}

    @Inject EntityManager em;

    private Session session() {
        return em.unwrap(Session.class);
    }

    /**
     * Insert a {@code Running} row — or, for the queue (#952), a {@code Queued} one: no start, an accept
     * instant — or say why not. {@code ON CONFLICT DO NOTHING} names no
     * conflict target, so every unique index arbitrates and a refusal is an empty RETURNING, not
     * an aborted transaction. A retry's {@code root_run_id} is read from its original here: the
     * original's own root, or the original itself when it is a lineage's first run.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public Claim claim(NewRun run, boolean queued) {
        return session().doReturningWork(conn -> claim(conn, run, queued));
    }

    /**
     * {@link #claim(NewRun, boolean)} on a connection the caller holds, in its transaction. Every claim asks first that
     * its export is still the one the caller read (#2394): the id stored under its name, read under the share lock a
     * removal's exclusive lock excludes. A claim during a removal waits for it, then claims nothing — {@link Gone}, or
     * {@link Changed} when the name was applied again meanwhile; a removal after the claim waits for its commit, then
     * sees the run in flight. No start path can skip it: it is the claim. Under that same lock, the first run of a cron
     * slot asks the schedule stored now (#2868): the scheduler lists the slots first and starts them after, and an apply
     * may land in between.
     */
    public static Claim claim(Connection conn, NewRun run, boolean queued) {
        return switch (ExportManifestStore.standing(conn, run.tenantId(), run.exportName(), run.exportId())) {
            case GONE -> new Gone();
            case CHANGED -> new Changed();
            case SUSPENDED -> new Suspended(
                ExportManifestStore.unitSuspended(conn, run.tenantId(), run.exportName()).orElseThrow());
            case STORED -> stillOwed(conn, run) ? insert(conn, run, queued) : new Changed();
        };
    }

    /**
     * Whether the stored schedule still owes the slot {@code run} is for: its tenant is not paused, nor came back after the
     * slot (#2869). A run of no slot, and a retry of one, need none.
     */
    private static boolean stillOwed(Connection conn, NewRun run) {
        if (!(run.cause() instanceof RunCause.Scheduled slot) || run.attempt() > 1) return true;
        return Jdbc.queryOne(conn, "ExportRunLedger.stillOwed", "SELECT schedule, "
                + PausedTenants.since("scheduled_since", "tenant_id") + " FROM connector.export_manifest WHERE tenant_id = ? "
                + "AND id = ? AND schedule IS NOT NULL AND " + PausedTenants.active("tenant_id"), ps -> {
                ps.setLong(1, run.tenantId());
                ps.setObject(2, run.exportId());
            }, rs -> DueRule.isSlot(rs.getString(1), Jdbc.instant(rs, 2), slot.occurrence())).orElse(false);
    }

    private static Claim insert(Connection conn, NewRun run, boolean queued) {
        String name = run.exportName().toLowerCase(Locale.ROOT);
        Subject subject = Subject.of(run.cause());
        // What "already delivered" means is the cause's: its cron slot, or its event (#2233). A NULL never matches.
        return Jdbc.<Claim>queryOne(conn, "ExportRunLedger.claim",
                "INSERT INTO connector.export_run (tenant_id, export_id, export_name, scope, "
              + "entity_name, destination_kind, manifest_sha256, trigger, triggered_by, "
              + "occurrence, artifact_time, attempt, retry_of, root_run_id, status, started_at, queued_at, "
              + "event_id, doc_key, entry_seq, metric, destination_sha256, decisions) "
              + "SELECT ?::bigint, ?::uuid, ?, ?, ?, ?, ?, ?, ?::bigint, ?::timestamptz, "
              + "?::timestamptz, ?::int, ?::uuid, "
              + "(SELECT COALESCE(o.root_run_id, o.id) FROM connector.export_run o "
              + " WHERE o.tenant_id = ? AND o.id = ?::uuid), ?, "
              + "?::timestamptz, "
              + "CASE WHEN ?::boolean THEN now() ELSE NULL END, ?::bigint, ?, ?::bigint, ?, ?, ? "
              + "WHERE NOT EXISTS (SELECT 1 FROM connector.export_run WHERE tenant_id = ? "
              + "AND export_id = ?::uuid AND (occurrence = ?::timestamptz OR event_id = ?::bigint) AND status = ?) "
              + "ON CONFLICT DO NOTHING RETURNING id",
                ps -> {
                    bindRun(ps, run, subject);
                    ps.setString(16, queued ? QUEUED : RUNNING);
                    // #2396: the claim's instant, on the clock a run's end is stamped with — never its transaction's
                    // start, which a claim that waited on the Export's row and run lock took before the previous end
                    ps.setObject(17, queued ? null : utc(Instant.now()));
                    ps.setBoolean(18, queued);
                    bindSubject(ps, 19, subject);
                    ps.setString(22, subject.metric());
                    ps.setString(23, run.destinationSha256());
                    ps.setBoolean(24, run.decisions());
                    ps.setLong(25, run.tenantId());
                    ps.setObject(26, run.exportId());   // #2394: what this Export delivered, never what its name did
                    ps.setObject(27, utc(subject.occurrence()));
                    ps.setObject(28, subject.eventId());
                    ps.setString(29, COMPLETED);
                },
                rs -> new Claimed(rs.getObject(1, UUID.class)))
            .orElseGet(() -> refusal(conn, run.tenantId(), run.exportId(), name, subject.occurrence(),
                subject.eventId()));
    }

    /**
     * Why a claim inserted nothing. A delivered occurrence first (the up-front NOT EXISTS, or the
     * delivered index); then a run in flight, named; anything else is this occurrence's attempt
     * already taken. The in-flight run may finish between the INSERT and this read; then there is
     * nothing to point at. For a scheduled occurrence that reads as a slot lost to a race; a run
     * with no occurrence (manual, or a manual retry) has no slot to lose, so it stays
     * {@code AlreadyRunning}, unnamed, and never reads as "already delivered". Delivered is this Export's
     * ({@code exportId}, #2394); in flight is its name's.
     */
    private static Claim refusal(Connection conn, long tenantId, UUID exportId, String name, Instant occurrence,
                                 Long eventId) {
        return Jdbc.<Claim>queryOne(conn, "ExportRunLedger.refusal",
                "SELECT EXISTS (SELECT 1 FROM connector.export_run WHERE tenant_id = ? "
              + "  AND export_id = ?::uuid AND (occurrence = ?::timestamptz OR event_id = ?::bigint) AND status = ?), "
              + "(SELECT id FROM connector.export_run WHERE tenant_id = ? AND export_name = ? "
              + "  AND status IN (?, ?))",
                ps -> {
                    ps.setLong(1, tenantId);
                    ps.setObject(2, exportId);
                    ps.setObject(3, utc(occurrence));
                    ps.setObject(4, eventId);
                    ps.setString(5, COMPLETED);
                    ps.setLong(6, tenantId);
                    ps.setString(7, name);
                    ps.setString(8, QUEUED);
                    ps.setString(9, RUNNING);
                },
                rs -> {
                    UUID running = rs.getObject(2, UUID.class);
                    if (rs.getBoolean(1)) return new OccurrenceTaken();
                    if (running == null && (occurrence != null || eventId != null)) return new OccurrenceTaken();
                    return new AlreadyRunning(running);
                }).orElseThrow();
    }

    /**
     * A run that failed before it started (#2233): a delivery whose subscription no longer holds, at its reservation or
     * when it is taken. Every failed delivery is a {@code Failed} run, so {@code lm export retry} covers it. Its span is
     * zero ({@code started_at = ended_at}), as a queued run that never starts ends: the V68 CHECK gives every row past
     * {@code Queued} a start. Both are the insert's instant on the JVM's clock, as a claim's start (#2396): never the
     * transaction's start, which a drainer that waited on the Export's row took before the previous run ended.
     * {@code reason} is a sentence the caller built, never a third party's.
     */
    public static UUID insertFailed(Connection conn, NewRun run, ExportFailureCode code, String reason) {
        Subject subject = Subject.of(run.cause());
        return Jdbc.queryOne(conn, "ExportRunLedger.insertFailed",
                "INSERT INTO connector.export_run (tenant_id, export_id, export_name, scope, entity_name, "
              + "destination_kind, manifest_sha256, trigger, triggered_by, occurrence, artifact_time, attempt, "
              + "retry_of, root_run_id, status, started_at, ended_at, failure_code, failure_reason, event_id, doc_key, "
              + "entry_seq, metric, destination_sha256, decisions) SELECT ?::bigint, ?::uuid, ?, ?, ?, ?, ?, ?, "
              + "?::bigint, ?::timestamptz, ?::timestamptz, ?::int, ?::uuid, (SELECT COALESCE(o.root_run_id, o.id) "
              + "FROM connector.export_run o WHERE o.tenant_id = ? AND o.id = ?::uuid), ?, ?::timestamptz, ?::timestamptz, "
              + "?, ?, ?::bigint, ?, ?::bigint, ?, ?, ? "
              + "RETURNING id",
                ps -> {
                    bindRun(ps, run, subject);
                    ps.setString(16, ExportRunStatus.FAILED.sqlValue());
                    OffsetDateTime at = utc(Instant.now());   // #2396: the insert's instant, as a claim's start
                    ps.setObject(17, at);
                    ps.setObject(18, at);
                    ps.setString(19, code.sqlValue());
                    ps.setString(20, reason);
                    bindSubject(ps, 21, subject);
                    ps.setString(24, subject.metric());
                    ps.setString(25, run.destinationSha256());
                    ps.setBoolean(26, run.decisions());
                },
                rs -> rs.getObject(1, UUID.class)).orElseThrow();
    }

    /**
     * What a run's cause writes in its own columns — its cron slot, or its fact and document (#2233) — in one place:
     * a new cause is one more case the compiler asks for here, with its own "already delivered" column.
     */
    private record Subject(Instant occurrence, Long eventId, String docKey, Long entrySeq, String metric) {
        static Subject of(RunCause cause) {
            return switch (cause) {
                case RunCause.Manual m -> new Subject(null, null, null, null, null);
                case RunCause.Scheduled s -> new Subject(s.occurrence(), null, null, null, null);
                case RunCause.Entered e -> new Subject(null, e.eventId(), e.docKey(), e.entrySeq(), null);
                // a metric run names its result when it reads it, never at its claim (#2242)
                case RunCause.Published p -> new Subject(null, null, null, null, p.metric());
            };
        }
    }

    /** The first fifteen parameters both inserts share: the run's identity, definition, cause and lineage. */
    private static void bindRun(PreparedStatement ps, NewRun run, Subject subject) throws SQLException {
        ps.setLong(1, run.tenantId());
        ps.setObject(2, run.exportId());
        ps.setString(3, run.exportName().toLowerCase(Locale.ROOT));
        ps.setString(4, run.scope());
        ps.setString(5, run.entityName());
        ps.setString(6, run.destinationKind());
        ps.setString(7, run.manifestSha256());
        ps.setString(8, run.trigger().sqlValue());
        if (run.triggeredBy() == null) ps.setNull(9, Types.BIGINT);
        else ps.setLong(9, run.triggeredBy());
        ps.setObject(10, utc(subject.occurrence()));
        ps.setObject(11, utc(run.artifactTime()));
        ps.setInt(12, run.attempt());
        ps.setObject(13, run.retryOf());
        ps.setLong(14, run.tenantId());
        ps.setObject(15, run.retryOf());
    }

    /** {@code event_id, doc_key, entry_seq} from {@code first}. */
    private static void bindSubject(PreparedStatement ps, int first, Subject subject) throws SQLException {
        ps.setObject(first, subject.eventId());
        ps.setString(first + 1, subject.docKey());
        ps.setObject(first + 2, subject.entrySeq());
    }

    /** Whether {@code export} has a run {@code Queued} or {@code Running} (#2242: a metric retry waits for it to end). */
    public static boolean inFlight(Connection c, long tenant, String export) {
        return runInFlight(c, tenant, export).isPresent();
    }

    /** The run of {@code export} {@code Queued} or {@code Running}, if any — at most one, by index (#2394: a removal waits for it). */
    public static Optional<UUID> runInFlight(Connection c, long tenant, String export) {
        return Jdbc.queryOne(c, "ExportRunLedger.inFlight", "SELECT id FROM connector.export_run WHERE tenant_id = ? "
                + "AND export_name = ? AND status IN (?, ?)",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, export.toLowerCase(Locale.ROOT));
                ps.setString(3, QUEUED);
                ps.setString(4, RUNNING);
            },
            rs -> rs.getObject(1, UUID.class));
    }

    /** A delivery as {@code GET …/deliveries/{id}} shows it (#2242): its state, and the run that took or closed it. */
    public record DeliveryState(UUID id, String status, UUID runId) {}

    /**
     * One delivery of {@code export}, read under the caller's tenant: one this Export owes, never one of an Export
     * removed before it was applied under the same name (#2394). While it waits it names no run: its {@code run_id}
     * then is the run its next attempt retries, which is no answer to "which run took it".
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public Optional<DeliveryState> deliveryState(ExportManifestStore.Row export, UUID id) {
        return session().doReturningWork(conn -> Jdbc.queryOne(conn, "ExportRunLedger.deliveryState",
                "SELECT id, status, CASE WHEN status = 'Pending' THEN NULL ELSE run_id END "
              + "FROM connector.export_obligation WHERE tenant_id = ? AND export_name = ? AND export_id = ? AND id = ?",
                ps -> {
                    ps.setLong(1, export.tenantId());
                    ps.setString(2, export.name());
                    ps.setObject(3, export.id());
                    ps.setObject(4, id);
                },
                rs -> new DeliveryState(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class))));
    }

    /** A metric result already handled at an address: the run that handled it, and where its bytes are. */
    public record Handled(UUID runId, String location) {}

    /**
     * The run of {@code export} that already handled {@code generation} at the destination address
     * {@code destinationSha256} (#2242): delivered there, or found the same as the last file there. Its location is
     * where those bytes are: its own, or the matched run's. This Export's only (#2394): an Export applied again after a
     * removal owes again what the removed one handled.
     */
    public static Optional<Handled> handled(Connection c, ExportManifestStore.Row export, String destinationSha256,
                                            long generation) {
        return Jdbc.queryOne(c, "ExportRunLedger.handled", "SELECT r.id, coalesce(r.location, s.location) "
                + "FROM connector.export_run r LEFT JOIN connector.export_run s ON s.id = r.same_as_run_id "
                + "WHERE r.tenant_id = ? AND r.export_id = ? AND r.destination_sha256 = ? AND r.generation = ? "
                // written out, as the partial index's predicate is: a bound status would not prove it
                + "AND r.status IN ('Completed', 'Unchanged')",
            ps -> {
                ps.setLong(1, export.tenantId());
                ps.setObject(2, export.id());
                ps.setString(3, destinationSha256);
                ps.setLong(4, generation);
            },
            rs -> new Handled(rs.getObject(1, UUID.class), rs.getString(2)));
    }

    /** The last file an Export delivered to one destination address (#2242): its run, its SHA-256, where it is. */
    public record LastFile(UUID runId, String sha256, String location) {}

    /**
     * The last {@code Completed} metric run of {@code export} at {@code destinationSha256}, the newest end first: this
     * Export's (#2394), never one removed before it was applied under its name.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public Optional<LastFile> lastMetricFile(ExportManifestStore.Row export, String destinationSha256) {
        // a metric's file is always one result's
        return lastFile(export, destinationSha256, "AND generation IS NOT NULL ");
    }

    /**
     * The last {@code Completed} decisions run (#2294) of {@code export} at {@code destinationSha256}, the newest end
     * first. A metric's file is never the one a decisions run compares with, nor the reverse.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public Optional<LastFile> lastDecisionsFile(ExportManifestStore.Row export, String destinationSha256) {
        return lastFile(export, destinationSha256, "AND decisions ");
    }

    /**
     * {@code source}: the source's own predicate, written out as its partial index's is. The name stays in the predicate
     * for the indexes that lead with it; the id says whose.
     */
    private Optional<LastFile> lastFile(ExportManifestStore.Row export, String destinationSha256, String source) {
        return session().doReturningWork(conn -> Jdbc.queryOne(conn, "ExportRunLedger.lastDelivered",
                "SELECT id, sha256, location FROM connector.export_run WHERE tenant_id = ? AND export_name = ? "
              + "AND export_id = ? AND destination_sha256 = ? AND status = 'Completed' " + source
              + "ORDER BY ended_at DESC, id LIMIT 1",
                ps -> {
                    ps.setLong(1, export.tenantId());
                    ps.setString(2, export.name());
                    ps.setObject(3, export.id());
                    ps.setString(4, destinationSha256);
                },
                rs -> new LastFile(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3))));
    }

    /**
     * A metric or decisions run that wrote nothing (#2242, #2294): its file had the same bytes as {@code sameAs}'s, the
     * last delivered to the same address. Its receipt is the file it would have been — counts and SHA-256 — and, for a
     * metric, the result it read; a decisions run has none ({@code generation} null) and keeps its artifact time.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public boolean unchanged(UUID runId, Instant endedAt, Long generation, Instant artifactTime, SnapshotStats stats,
                             UUID sameAs, String destinationSha256) {
        return session().doReturningWork(conn -> Jdbc.update(conn, "ExportRunLedger.unchanged",
                "UPDATE connector.export_run SET status = ?, ended_at = ?, generation = ?, artifact_time = ?, "
              + "row_count = ?, byte_count = ?, sha256 = ?, same_as_run_id = ?, "
              + "destination_sha256 = coalesce(?, destination_sha256) WHERE id = ? AND status = ?",
                ps -> {
                    ps.setString(1, UNCHANGED);
                    ps.setObject(2, utc(endedAt));
                    ps.setObject(3, generation);
                    ps.setObject(4, utc(artifactTime));
                    ps.setLong(5, stats.rowCount());
                    ps.setLong(6, stats.byteCount());
                    ps.setString(7, stats.sha256Hex());
                    ps.setObject(8, sameAs);
                    ps.setString(9, destinationSha256);
                    ps.setObject(10, runId);
                    ps.setString(11, RUNNING);
                }) == 1);
    }

    /**
     * Record the delivery receipt, with a metric run's result (#2242): the generation it delivered and its
     * {@code computed_at}, which its name's date tokens resolved against — both null for an entity run; and an entity
     * run's joined metrics' results its rows were read from (#2288, {@code stats.metricsRead()}). False when the
     * row is no longer Running (reaped or failed).
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public boolean complete(UUID runId, Instant endedAt, SnapshotStats stats, PublishedArtifact artifact,
                            Long generation, Instant artifactTime) {
        return complete(runId, endedAt, stats, artifact, generation, artifactTime, null);
    }

    /** {@link #complete(UUID, Instant, SnapshotStats, PublishedArtifact, Long, Instant)}, and a decisions run's address. */
    @Transactional(Transactional.TxType.MANDATORY)
    public boolean complete(UUID runId, Instant endedAt, SnapshotStats stats, PublishedArtifact artifact,
                            Long generation, Instant artifactTime, String destinationSha256) {
        return session().doReturningWork(conn -> Jdbc.update(conn, "ExportRunLedger.complete",
                "UPDATE connector.export_run SET status = ?, ended_at = ?, row_count = ?, "
              + "byte_count = ?, sha256 = ?, location = ?, version_id = ?, etag = ?, "
              + "generation = coalesce(?, generation), artifact_time = coalesce(?, artifact_time), "
              + "metrics_read = ?::jsonb, destination_sha256 = coalesce(?, destination_sha256) "
              + "WHERE id = ? AND status = ?",
                ps -> {
                    ps.setString(1, COMPLETED);
                    ps.setObject(2, utc(endedAt));
                    ps.setLong(3, stats.rowCount());
                    ps.setLong(4, stats.byteCount());
                    ps.setString(5, stats.sha256Hex());
                    ps.setString(6, artifact.location());
                    ps.setString(7, artifact.versionId());
                    ps.setString(8, artifact.etag());
                    ps.setObject(9, generation);
                    ps.setObject(10, utc(artifactTime));
                    ps.setString(11, MetricRead.toJson(stats.metricsRead()));
                    ps.setString(12, destinationSha256);
                    ps.setObject(13, runId);
                    ps.setString(14, RUNNING);
                }) == 1);
    }

    /** Record why a run failed. False when the row is no longer Running. {@code reason} must
     *  already be a sanitized, caller-built sentence — never a raw third-party message. */
    @Transactional(Transactional.TxType.MANDATORY)
    public boolean fail(UUID runId, Instant endedAt, ExportFailureCode code, String reason) {
        return session().doReturningWork(conn -> Jdbc.update(conn, "ExportRunLedger.fail",
                "UPDATE connector.export_run SET status = ?, ended_at = ?, failure_code = ?, "
              + "failure_reason = ? WHERE id = ? AND status = ?",
                ps -> {
                    ps.setString(1, ExportRunStatus.FAILED.sqlValue());
                    ps.setObject(2, utc(endedAt));
                    ps.setString(3, code.sqlValue());
                    ps.setString(4, reason);
                    ps.setObject(5, runId);
                    ps.setString(6, RUNNING);
                }) == 1);
    }

    /**
     * How an entry run ended for its Export's queue (#2234): its delivery ({@code cause}), the definition it ran under
     * ({@code runSha256}), and what its failure does to the queue.
     */
    public record DeliveryEnd(long tenant, String export, RunCause cause, String runSha256,
                              QueueReaction reaction) {}

    /**
     * {@link #fail(UUID, Instant, ExportFailureCode, String)}, then the queue's reaction in the same transaction — and
     * only when the run was still {@code Running}: a run the reaper already ended moves neither its delivery nor the
     * queue. {@code end} is null for a run that took no delivery.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public boolean fail(UUID runId, Instant endedAt, ExportFailureCode code, String reason, DeliveryEnd end) {
        if (!fail(runId, endedAt, code, reason)) return false;
        if (end != null) reacted(runId, end);
        return true;
    }

    /**
     * Spec 2026-11-30 §10's reaction to a failed entry run. The document's failure lets the queue go on (and releases
     * a hold: the destination answered). A destination failure puts the delivery back at its turn, the head of its
     * queue, then holds the queue — unless the Export was re-applied while the attempt ran: read under the share lock
     * an apply waits on, a definition other than the run's is tried at once, never held by an attempt it did not make.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public void reacted(UUID runId, DeliveryEnd end) {
        session().doWork(conn -> {
            if (end.reaction() == QueueReaction.GO_ON) {
                ExportQueueHold.release(conn, end.tenant(), end.export());
                return;
            }
            // an entry's delivery is its fact's; a metric's names no event and is the one this run took (#2242)
            if (end.cause() instanceof RunCause.Entered entered)
                ExportObligations.requeue(conn, end.tenant(), end.export(), entered.eventId(), runId);
            else
                ExportObligations.requeueTakenBy(conn, end.tenant(), end.export(), runId);
            boolean sameDefinition = ExportManifestStore.lockForClaim(conn, end.tenant(), end.export())
                .map(row -> AuditRecorder.sha256(row.yaml()).equals(end.runSha256()))
                .orElse(false);
            if (sameDefinition) ExportQueueHold.hold(conn, end.tenant(), end.export(), runId, end.reaction());
        });
    }

    /**
     * One run of this export in this tenant; empty when the id belongs to another export — another name, or the same
     * name before a removal (#2394): an Export applied again starts with no history.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public Optional<ExportRunView> find(ExportManifestStore.Row export, UUID runId) {
        return session().doReturningWork(conn -> Jdbc.queryOne(conn, "ExportRunLedger.find",
                "SELECT " + COLUMNS + " FROM connector.export_run "
              + "WHERE tenant_id = ? AND export_name = ? AND export_id = ? AND id = ?",
                ps -> {
                    ps.setLong(1, export.tenantId());
                    ps.setString(2, export.name());
                    ps.setObject(3, export.id());
                    ps.setObject(4, runId);
                },
                rs -> view(rs)));
    }

    /**
     * The export's runs, newest first; {@code limit} is the caller's already-clamped page size. Only this Export's: the
     * runs of one removed before it was applied under the same name stay in the table, served by no door (#2394).
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public List<ExportRunView> list(ExportManifestStore.Row export, int limit) {
        return session().doReturningWork(conn -> Jdbc.query(conn, "ExportRunLedger.list",
                "SELECT " + COLUMNS + " FROM connector.export_run "
              + "WHERE tenant_id = ? AND export_name = ? AND export_id = ? ORDER BY started_at DESC, id LIMIT ?",
                ps -> {
                    ps.setLong(1, export.tenantId());
                    ps.setString(2, export.name());
                    ps.setObject(3, export.id());
                    ps.setInt(4, limit);
                },
                rs -> view(rs)));
    }

    /** How an Export's last run ended (#2697); {@code failureCode} on a Failed one only. */
    public record LastRun(ExportRunStatus status, Instant endedAt,
                          @JsonInclude(JsonInclude.Include.NON_NULL) ExportFailureCode failureCode) {}

    /**
     * The newest ended run of every Export of the tenant, by name; none for one that never ran. A run in flight is
     * passed over: until it ends, the one before it still stands. Only the stored Export's own runs, as {@link #list}.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public Map<String, LastRun> lastEnded(long tenantId) {
        return session().doReturningWork(conn -> Jdbc.query(conn, "ExportRunLedger.lastEnded",
                "SELECT m.name, r.status, r.ended_at, r.failure_code FROM connector.export_manifest m "
              + "CROSS JOIN LATERAL (SELECT status, ended_at, failure_code FROM connector.export_run "
              + "WHERE tenant_id = m.tenant_id AND export_name = m.name AND export_id = m.id AND ended_at IS NOT NULL "
              + "ORDER BY started_at DESC, id LIMIT 1) r WHERE m.tenant_id = ?",
                ps -> ps.setLong(1, tenantId),
                rs -> Map.entry(rs.getString(1), new LastRun(ExportRunStatus.fromSql(rs.getString(2)), Jdbc.instant(rs, 3),
                    rs.getString(4) == null ? null : ExportFailureCode.fromSql(rs.getString(4))))))
            .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** What a retry of a run needs: the run's status (only a Failed one is retryable), the
     *  trigger, occurrence and artifact time it inherits, the next attempt of its lineage, and its source. */
    public record RetrySeed(ExportRunStatus status, ExportTrigger trigger, Instant occurrence,
                            Instant artifactTime, int nextAttempt, Long eventId, String metric, boolean decisions) {}

    /**
     * The seed for retrying {@code runId}. Its lineage is every run sharing its
     * {@code COALESCE(root_run_id, id)} — the original and all its retries, however deep —
     * and {@code nextAttempt} is one past the highest attempt there. Empty when the id is not
     * one of this export's runs.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public Optional<RetrySeed> retrySeed(ExportManifestStore.Row export, UUID runId) {
        return session().doReturningWork(conn -> Jdbc.queryOne(conn, "ExportRunLedger.retrySeed",
                "SELECT e.status, e.trigger, e.occurrence, e.artifact_time, e.event_id, e.metric, e.decisions, "
              + "(SELECT max(l.attempt) FROM connector.export_run l WHERE l.tenant_id = e.tenant_id "
              + "  AND COALESCE(l.root_run_id, l.id) = COALESCE(e.root_run_id, e.id)) "
              + "FROM connector.export_run e WHERE e.tenant_id = ? AND e.export_name = ? AND e.export_id = ? AND e.id = ?",
                ps -> {
                    ps.setLong(1, export.tenantId());
                    ps.setString(2, export.name());
                    ps.setObject(3, export.id());
                    ps.setObject(4, runId);
                },
                rs -> new RetrySeed(ExportRunStatus.fromSql(rs.getString(1)),
                    ExportTrigger.fromSql(rs.getString(2)), Jdbc.instant(rs, 3),
                    Jdbc.instant(rs, 4), rs.getInt(8) + 1, (Long) rs.getObject(5), rs.getString(6), rs.getBoolean(7))));
    }

    /** Whether an attempt before {@code runId}, of its lineage, was lost by the hub: its file may have been published (#2843). */
    @Transactional(Transactional.TxType.MANDATORY)
    public boolean followsLost(UUID runId) {
        return session().doReturningWork(conn -> Jdbc.exists(conn, "ExportRunLedger.followsLost",
            "SELECT 1 FROM connector.export_run r JOIN connector.export_run p ON p.tenant_id = r.tenant_id AND p.id <> r.id "
          + "AND COALESCE(p.root_run_id, p.id) = COALESCE(r.root_run_id, r.id) WHERE r.id = ? AND p.failure_code = ?",
            ps -> {
                ps.setObject(1, runId);
                ps.setString(2, ExportFailureCode.INTERRUPTED.sqlValue());
            }));
    }

    /** The delivery of {@code eventId} the export owes (#2233, #2394), on the request's connection. */
    @Transactional(Transactional.TxType.MANDATORY)
    public Optional<ExportObligations.Obligation> delivery(ExportManifestStore.Row export, long eventId) {
        return session().doReturningWork(conn ->
            ExportObligations.ofEvent(conn, export.tenantId(), export.name(), export.id(), eventId));
    }

    /** {@link ExportObligations#requeue}, on the request's connection. */
    @Transactional(Transactional.TxType.MANDATORY)
    public boolean requeue(long tenantId, String exportName, long eventId, UUID takenBy) {
        return session().doReturningWork(conn ->
            ExportObligations.requeue(conn, tenantId, exportName.toLowerCase(Locale.ROOT), eventId, takenBy));
    }

    /** {@link ExportObligations#pending}, on the request's connection. */
    @Transactional(Transactional.TxType.MANDATORY)
    public List<ExportObligations.Pending> pending(ExportManifestStore.Row export) {
        return session().doReturningWork(conn ->
            ExportObligations.pending(conn, export.tenantId(), export.name(), export.id(), export.scope()));
    }

    private static ExportRunView view(ResultSet rs) throws SQLException {
        String code = rs.getString(20);
        return new ExportRunView(
            rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
            rs.getString(5), ExportTrigger.fromSql(rs.getString(6)), (Long) rs.getObject(7),
            Jdbc.instant(rs, 8), rs.getInt(9), rs.getObject(10, UUID.class),
            ExportRunStatus.fromSql(rs.getString(11)), Jdbc.instant(rs, 12),
            Jdbc.instant(rs, 13), (Long) rs.getObject(14), (Long) rs.getObject(15),
            rs.getString(16), rs.getString(17), rs.getString(18), rs.getString(19),
            code == null ? null : ExportFailureCode.fromSql(code), rs.getString(21),
            (Long) rs.getObject(22), rs.getString(23), (Long) rs.getObject(24), rs.getString(25),
            (Long) rs.getObject(26), rs.getObject(27, UUID.class), rs.getString(28),
            MetricRead.fromJson(rs.getString(29)), rs.getBoolean(30));
    }

    private static OffsetDateTime utc(Instant t) {
        return t == null ? null : t.atOffset(ZoneOffset.UTC);
    }
}

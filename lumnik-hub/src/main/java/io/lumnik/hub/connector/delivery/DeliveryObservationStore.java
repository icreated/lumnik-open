package io.lumnik.hub.connector.delivery;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.domain.ConnectorRunStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** {@code connector.delivery_observation} and the runs it replays (#2274), on the admin datasource. */
final class DeliveryObservationStore {

    private static final String LABEL = "DeliveryObservationStore";
    private static final String COLUMNS = "state, reason, fingerprint, baseline_at, last_judged, replayed_started_at, "
        + "replayed_id, consumed_at, streak_since, streak_floor, decision_key, connector_epoch, endpoint_epoch";
    static final int PAGE = 1000;
    private static final String RUN_COLUMNS = "started_at, id, ended_at, status, source_coverage_at, files_unchanged";

    private DeliveryObservationStore() {}

    /** An observation as stored, with the epochs it reconciled. */
    record Stored(Observation observation, long connectorEpoch, long endpointEpoch) {}

    static Optional<Stored> lock(Connection c, UUID connectorId, UUID endpointId) {
        return Jdbc.queryOne(c, LABEL, "SELECT " + COLUMNS + " FROM connector.delivery_observation "
                + "WHERE connector_id = ? AND endpoint_id = ? FOR UPDATE",
            ps -> {
                ps.setObject(1, connectorId);
                ps.setObject(2, endpointId);
            },
            DeliveryObservationStore::stored);
    }

    /** The upsert, built from {@link #COLUMNS}: a new column is one edit. */
    private static final String SAVE_SQL;

    static {
        List<String> cols = Arrays.stream(COLUMNS.split(",")).map(String::trim).toList();
        SAVE_SQL = "INSERT INTO connector.delivery_observation (tenant_id, connector_id, endpoint_id, " + COLUMNS
            + ") VALUES (?, ?, ?" + ", ?".repeat(cols.size()) + ") ON CONFLICT (connector_id, endpoint_id) DO UPDATE SET "
            + String.join(", ", cols.stream().map(col -> col + " = EXCLUDED." + col).toList());
    }

    static void save(Connection c, long tenant, UUID connectorId, UUID endpointId, Observation o, long connectorEpoch,
                     long endpointEpoch) {
        Jdbc.update(c, LABEL, SAVE_SQL, ps -> {
                ps.setLong(1, tenant);
                ps.setObject(2, connectorId);
                ps.setObject(3, endpointId);
                ps.setString(4, o.state().name());
                ps.setString(5, o.reason());
                ps.setString(6, o.fingerprint());
                ps.setTimestamp(7, ts(o.baselineAt()));
                ps.setTimestamp(8, ts(o.lastJudged()));
                ps.setTimestamp(9, o.replayedTo() == null ? null : ts(o.replayedTo().startedAt()));
                ps.setObject(10, o.replayedTo() == null ? null : o.replayedTo().id());
                ps.setTimestamp(11, ts(o.consumedAt()));
                ps.setTimestamp(12, ts(o.streakSince()));
                ps.setTimestamp(13, ts(o.streakFloor()));
                ps.setString(14, o.decisionKey());
                ps.setLong(15, connectorEpoch);
                ps.setLong(16, endpointEpoch);
            });
    }

    /** The connector's observations of endpoints it no longer has, or all of them when {@code keep} is empty. */
    static void deleteOthers(Connection c, long tenant, UUID connectorId, List<UUID> keep) {
        Jdbc.update(c, LABEL, "DELETE FROM connector.delivery_observation WHERE tenant_id = ? AND connector_id = ? "
            + "AND NOT (endpoint_id = ANY (?))", ps -> {
                ps.setLong(1, tenant);
                ps.setObject(2, connectorId);
                ps.setArray(3, ps.getConnection().createArrayOf("uuid", keep.toArray()));
            });
    }

    /**
     * The endpoint's last run started at or before {@code t}, in replay order, that no run still running precedes —
     * the cursor never passes a run that has not ended; null when none.
     */
    static RunRef lastRunAtOrBefore(Connection c, UUID endpointId, Instant t) {
        return Jdbc.queryOne(c, LABEL, "SELECT r.started_at, r.id FROM connector.connector_run r WHERE r.endpoint_id = ? "
                + "AND r.started_at <= ? AND NOT EXISTS (SELECT 1 FROM connector.connector_run u "
                + "WHERE u.endpoint_id = r.endpoint_id AND u.ended_at IS NULL AND u.started_at IS NOT NULL "
                + "AND (u.started_at, u.id) <= (r.started_at, r.id)) ORDER BY r.started_at DESC, r.id DESC LIMIT 1",
            ps -> {
                ps.setObject(1, endpointId);
                ps.setTimestamp(2, ts(t));
            },
            rs -> new RunRef(Jdbc.instant(rs, 1), rs.getObject(2, UUID.class))).orElse(null);
    }

    /** The statuses of a run that may attest a file ({@link RunFact#attests}). */
    private static final List<String> ATTESTING_STATUSES = Arrays.stream(ConnectorRunStatus.values())
        .filter(ConnectorRunStatus::mayAttest).map(ConnectorRunStatus::sqlValue).toList();

    /** The runs that attest a file, as literals: a status that may, and a coverage. */
    private static final String ATTESTING = "status IN (" + ATTESTING_STATUSES.stream().map(s -> "'" + s + "'")
        .collect(Collectors.joining(", ")) + ") AND source_coverage_at IS NOT NULL";

    /**
     * The newest of {@code probe} over each status that may attest, its status a literal: a status list would match no
     * partial index's predicate, and each probe reads the first entry of its own, V120's or V137's.
     */
    private static String newestOverStatuses(Function<String, String> probe) {
        return "greatest(" + ATTESTING_STATUSES.stream().map(probe).collect(Collectors.joining(", ")) + ")";
    }

    /**
     * The newest file a run read to its end, credited or not (#2281), as a column of a query over an observation
     * ({@code o}): what {@code lm connector get} calls the last file.
     */
    static final String LAST_FILE_OF_ENDPOINT = newestOverStatuses(status -> "(SELECT max(r.source_coverage_at) "
        + "FROM connector.connector_run r WHERE r.endpoint_id = o.endpoint_id AND r.status = '" + status + "' "
        + "AND r.source_coverage_at IS NOT NULL)");

    /** {@link #LAST_FILE_OF_ENDPOINT} of one observed endpoint; null when no run read one. */
    static Instant lastFile(Connection c, UUID connectorId, UUID endpointId) {
        return Jdbc.queryOne(c, LABEL, "SELECT " + LAST_FILE_OF_ENDPOINT + " FROM connector.delivery_observation o "
                + "WHERE o.connector_id = ? AND o.endpoint_id = ?",
            ps -> {
                ps.setObject(1, connectorId);
                ps.setObject(2, endpointId);
            },
            rs -> Jdbc.instant(rs, 1)).orElse(null);
    }

    static final String LAST_FILE_SQL = "SELECT " + newestOverStatuses(status -> "(SELECT "
        + "max(source_coverage_at) FROM connector.connector_run WHERE endpoint_id = ? AND status = '" + status + "' "
        + "AND source_coverage_at IS NOT NULL AND (started_at, id) <= (?, ?) AND source_coverage_at <= ?)");

    /**
     * A decision's last file (#2281): the newest file a run read to its end at or before {@code deadline}, among the
     * runs that attest at or before {@code proof}, credited or not; null when none.
     */
    static Instant lastFile(Connection c, UUID endpointId, RunRef proof, Instant deadline) {
        return Jdbc.queryOne(c, LABEL, LAST_FILE_SQL,
            ps -> {
                for (int i = 0; i < ATTESTING_STATUSES.size(); i++) {
                    ps.setObject(4 * i + 1, endpointId);
                    ps.setTimestamp(4 * i + 2, ts(proof.startedAt()));
                    ps.setObject(4 * i + 3, proof.id());
                    ps.setTimestamp(4 * i + 4, ts(deadline));
                }
            },
            rs -> Jdbc.instant(rs, 1)).orElse(null);
    }

    /**
     * The runs that attest at or before the cursor whose coverage may still deliver a deadline not judged yet: above
     * {@code max(lastJudged, consumed)} — a coverage at or below it is below every floor to come.
     */
    static List<RunFact> earlier(Connection c, UUID endpointId, Observation o) {
        if (o.replayedTo() == null) return List.of();
        Instant above = o.consumedAt() != null && o.consumedAt().isAfter(o.lastJudged()) ? o.consumedAt()
            : o.lastJudged();
        // a coverage is never after its run's start (V116): started_at > above bounds the scan to the runs since
        return Jdbc.query(c, LABEL, "SELECT " + RUN_COLUMNS + " FROM connector.connector_run WHERE endpoint_id = ? "
                + "AND " + ATTESTING + " AND (started_at, id) <= (?, ?) AND started_at > ? AND source_coverage_at > ?",
            ps -> {
                ps.setObject(1, endpointId);
                ps.setTimestamp(2, ts(o.replayedTo().startedAt()));
                ps.setObject(3, o.replayedTo().id());
                ps.setTimestamp(4, ts(above));
                ps.setTimestamp(5, ts(above));
            },
            DeliveryObservationStore::fact);
    }

    /**
     * The runs after the cursor, any status, in replay order — at most {@link #PAGE}: a run that never ends holds the
     * cursor, and the tail behind it is not read again whole on every pass.
     */
    static List<RunFact> after(Connection c, UUID endpointId, RunRef cursor) {
        String sql = "SELECT " + RUN_COLUMNS + " FROM connector.connector_run WHERE endpoint_id = ? "
            + "AND started_at IS NOT NULL" + (cursor == null ? "" : " AND (started_at, id) > (?, ?)")
            + " ORDER BY started_at, id LIMIT " + PAGE;
        return Jdbc.query(c, LABEL, sql, ps -> bindAfter(ps, endpointId, cursor), DeliveryObservationStore::fact);
    }

    private static void bindAfter(PreparedStatement ps, UUID endpointId, RunRef cursor) throws SQLException {
        ps.setObject(1, endpointId);
        if (cursor == null) return;
        ps.setTimestamp(2, ts(cursor.startedAt()));
        ps.setObject(3, cursor.id());
    }

    private static Stored stored(ResultSet rs) throws SQLException {
        Instant replayedAt = Jdbc.instant(rs, "replayed_started_at");
        RunRef replayed = replayedAt == null ? null : new RunRef(replayedAt, rs.getObject("replayed_id", UUID.class));
        Observation o = new Observation(DeliveryState.valueOf(rs.getString("state")), rs.getString("reason"),
            rs.getString("fingerprint"), Jdbc.instant(rs, "baseline_at"), Jdbc.instant(rs, "last_judged"), replayed,
            Jdbc.instant(rs, "consumed_at"), Jdbc.instant(rs, "streak_since"), Jdbc.instant(rs, "streak_floor"),
            rs.getString("decision_key"));
        return new Stored(o, rs.getLong("connector_epoch"), rs.getLong("endpoint_epoch"));
    }

    private static RunFact fact(ResultSet rs) throws SQLException {
        return new RunFact(new RunRef(Jdbc.instant(rs, "started_at"), rs.getObject("id", UUID.class)),
            Jdbc.instant(rs, "ended_at"), rs.getString("status"), Jdbc.instant(rs, "source_coverage_at"),
            rs.getLong("files_unchanged"));
    }

    private static Timestamp ts(Instant t) {
        return t == null ? null : Timestamp.from(t);
    }
}

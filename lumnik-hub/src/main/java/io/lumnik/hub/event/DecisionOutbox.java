package io.lumnik.hub.event;

import io.lumnik.common.sql.Jdbc;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

/**
 * A decision in the outbox (#2294): the one statement its emitters write it with, and the ack that closes it. A decision
 * is born with the scopes that make it visible ({@code visible_scopes}, V132). An ack is the inbox's
 * {@link #ACK_TYPE} row, keyed {@link #ACK_KEY} and the decision's id.
 */
public final class DecisionOutbox {

    /** Every decision's event type starts with it. */
    public static final String DECISION_PREFIX = "decision.";
    /** The type of the row the inbox writes when a decision is acked. */
    public static final String ACK_TYPE = "annotation.decision.acked";
    /** An ack's dedup key: this, then the decision's id. */
    public static final String ACK_KEY = "ack:";

    private static final String INSERT = "INSERT INTO core.event_outbox "
        + "(tenant_id, event_type, source, entity, entity_key, payload, dedup_key, visible_scopes, occurred_at, created_at) "
        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, NOW(), NOW()) "
        + "ON CONFLICT (tenant_id, dedup_key) WHERE dedup_key IS NOT NULL DO NOTHING";

    private static final String ACK = "INSERT INTO core.event_outbox "
        + "(tenant_id, event_type, source, entity, entity_key, payload, dedup_key, occurred_at, created_at) "
        + "VALUES (?, '" + ACK_TYPE + "', ?, ?, ?, jsonb_build_object('decision_id', ?::bigint, 'by', ?::text), ?, "
        + "NOW(), NOW()) "
        + "ON CONFLICT (tenant_id, dedup_key) WHERE dedup_key IS NOT NULL DO NOTHING";

    private DecisionOutbox() {}

    /**
     * The ack of the decision aliased {@code d}, as the body of an {@code EXISTS} or a {@code NOT EXISTS}: the one
     * pairing the inbox and the decisions Export both read. Looked up by the key {@link #ack} writes: one
     * uq_event_outbox_dedup probe, whose one row then has its type checked, so no other writer's key can ever ack a
     * decision.
     */
    public static String ackMatch(String d) {
        return "SELECT 1 FROM core.event_outbox a WHERE a.tenant_id = " + d + ".tenant_id "
             + "AND a.dedup_key = '" + ACK_KEY + "' || " + d + ".id "
             + "AND a.event_type = '" + ACK_TYPE + "'";
    }

    /**
     * Acks decision {@code id} of {@code tenant} for user {@code by}, in its own autocommit statement. The ack carries
     * the decision's {@code entity} and {@code entityKey}. A decision already acked is not acked twice.
     */
    public static void ack(DataSource ds, long tenant, long id, String by, String entity, String entityKey) {
        Jdbc.update(ds, "DecisionOutbox.ack", ACK, ps -> {
            ps.setLong(1, tenant);
            ps.setString(2, "user:" + by);
            ps.setString(3, entity);
            ps.setString(4, entityKey);
            ps.setLong(5, id);
            ps.setString(6, by);
            ps.setString(7, ACK_KEY + id);
        });
    }

    /**
     * One decision row, as its emitter bounds it ({@link OutboxKey}). {@code dedupKey} null: none, every emit is a new
     * row. {@code scopes} empty: scopeless, out of a bound caller's reach.
     */
    public record Decision(long tenant, String type, String source, String entity, String entityKey, String payload,
                           String dedupKey, List<String> scopes) {}

    /** Writes {@code d} on the caller's connection; a decision already written under its dedup key is not written twice. */
    public static void emit(Connection c, String label, Decision d) {
        Jdbc.update(c, label, INSERT, ps -> bind(ps, d));
    }

    /** {@link #emit(Connection, String, Decision)} in its own autocommit statement. */
    public static void emit(DataSource ds, String label, Decision d) {
        Jdbc.update(ds, label, INSERT, ps -> bind(ps, d));
    }

    private static void bind(PreparedStatement ps, Decision d) throws SQLException {
        ps.setLong(1, d.tenant());
        ps.setString(2, d.type());
        ps.setString(3, d.source());
        ps.setString(4, d.entity());
        ps.setString(5, d.entityKey());
        ps.setString(6, d.payload());
        ps.setString(7, d.dedupKey());
        Jdbc.textArray(ps, 8, d.scopes());
    }
}

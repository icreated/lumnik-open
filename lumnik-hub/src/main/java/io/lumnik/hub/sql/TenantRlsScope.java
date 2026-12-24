package io.lumnik.hub.sql;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.transaction.Status;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Scopes a read-only JDBC connection to one tenant before a raw query runs against
 * the generic hub schema (fused views, connector tables). One source of truth for the
 * RLS boundary the raw-JDBC readers share — a divergence here would be a cross-tenant
 * leak, so it lives in exactly one place.
 *
 * <p><b>Precondition — call only from within an active transaction.</b> {@code SET LOCAL}
 * is transaction-scoped: on an autocommit connection each statement commits into its own
 * empty transaction and is discarded before the query, silently leaving RLS unenforced.
 *
 * <p>That precondition is now <b>enforced</b>, not merely documented. The guard this class
 * previously ruled out tested {@code getAutoCommit()}, which is unusable here because the
 * {@code %test} profile pins {@code readonly.jdbc.transactions=DISABLED} and so makes every
 * test connection autoCommit — including correct {@code @Transactional} paths.
 * {@link QuarkusTransaction#getStatus()} asks the transaction manager instead of the
 * connection, so it is independent of datasource enlistment and works under {@code %test}.
 * The guard refuses only a thread with no transaction at all ({@code STATUS_NO_TRANSACTION}):
 * any other status passes, exactly what the deprecated {@code isActive()} answered (#2562).
 *
 * <p>Why it earns its keep: the precondition was broken twice on 2026-08-11, in ways no test
 * could see. Removing {@code @Transactional} from the RAG chat door left the ask path without
 * an ambient transaction, and promoting {@code readonly.jdbc.transactions=disabled} to all
 * profiles made every readonly connection autoCommit even under a {@code @Transactional}
 * caller. Both silently unbound the tenant. A silent zero-rows is a bad failure mode for
 * something carrying tenant isolation; failing loudly is the point.
 */
public final class TenantRlsScope {

    private TenantRlsScope() {
    }

    /**
     * Pin the connection to {@code tenantId} for the ambient (request) transaction.
     * Read-only-ness is not this method's job: it is carried by the {@code lumnik_readonly}
     * role the datasource connects as (default_transaction_read_only=on, SELECT-only grants).
     *
     * <p>{@code SET LOCAL app.current_tenant} scopes RLS on hub tables to this tenant's
     * rows. {@code SET LOCAL} rides the ambient transaction — bound to it, no leak onto
     * the pooled connection, and no manual tx control (the connection may be JTA-enlisted).
     *
     * <p>{@code SET LOCAL search_path = ''} forces fully-qualified table refs: a BARE
     * table name does NOT resolve to a connector table, so an unqualified name cannot
     * bypass LeakGuard (which inspects schema-qualified refs) to read another scope's
     * table via the search path. {@code pg_catalog} functions still resolve (implicitly
     * searched), and qualified {@code connector.x} refs work.
     *
     * <p>{@code SET LOCAL TimeZone = 'UTC'} ({@link TemporalText#utcSession}): every reader that
     * scopes a connection here shows or compares dates, and must do so whatever zone the hub runs in
     * (#1304, #1325).
     */
    public static void applyTo(Connection c, long tenantId) throws SQLException {
        if (QuarkusTransaction.getStatus() == Status.STATUS_NO_TRANSACTION) {
            throw new IllegalStateException(
                "TenantRlsScope.applyTo requires an active transaction: SET LOCAL is "
                + "transaction-scoped, so without one the tenant binding and the empty "
                + "search_path are discarded before the query and RLS goes unenforced. "
                + "Wrap the read in QuarkusTransaction.requiringNew() or make the caller "
                + "@Transactional.");
        }
        bind(c, tenantId);
    }

    /**
     * {@link #applyTo} for a transaction the connection holds itself ({@code setAutoCommit(false)}), outside any JTA
     * transaction: a cursor declared {@code WITH HOLD} is computed at that transaction's commit, under these settings,
     * then fetched after it on the same connection with nothing left open (#1595). The precondition is the same, asked
     * of the connection instead of the transaction manager — without its own transaction, {@code SET LOCAL} would be
     * discarded and RLS goes unenforced.
     */
    public static void applyToOwnTransaction(Connection c, long tenantId) throws SQLException {
        if (c.getAutoCommit()) {
            throw new IllegalStateException(
                "TenantRlsScope.applyToOwnTransaction requires the connection's own transaction "
                + "(setAutoCommit(false)): SET LOCAL is transaction-scoped, and without one RLS goes unenforced.");
        }
        bind(c, tenantId);
    }

    /** The backslash rule (#1988), one text for {@link #bind}'s round-trip and {@link #pinReaderSession}. */
    static final String SCS_ON = "SET LOCAL standard_conforming_strings = on";

    /**
     * The readers' literal settings without a tenant: {@code standard_conforming_strings = on} and a UTC
     * {@code TimeZone}, both {@code SET LOCAL}, so the caller's transaction must be open (refused otherwise).
     * {@code search_path} is not pinned: the view's operators and casts resolve in {@code pg_catalog}, which
     * PostgreSQL searches first unless a {@code search_path} names it explicitly later. For DDL that inlines
     * manifest-authored values ({@code FilterSql.pinForInlining}); {@link #bind} builds the same settings in
     * its own round-trip.
     */
    public static void pinReaderSession(Connection c) throws SQLException {
        if (c.getAutoCommit())
            throw new IllegalStateException("reader pins need a transaction: SET LOCAL would not hold");
        try (Statement st = c.createStatement()) {
            st.execute(SCS_ON);
        }
        TemporalText.utcSession(c);
    }

    private static void bind(Connection c, long tenantId) throws SQLException {
        // No JDBC setReadOnly here, deliberately: Agroal (since Quarkus 3.33) refuses to
        // modify read-only state on a JTA-enlisted connection — every production caller is
        // enlisted, so the call 500'd all four readers (caught by the OTK publish proof,
        // never by %test, whose readonly datasource does not enlist). Read-only-ness is not
        // lost: this datasource runs as lumnik_readonly, whose ROLE carries
        // default_transaction_read_only=on and SELECT-only grants — the physical firewall
        // is the role, not a driver flag. TenantRlsScopeEnlistedIT pins the enlisted posture.
        try (Statement st = c.createStatement()) {
            // These three in one round-trip (the zone follows, shared with other readers). standard_conforming_strings (#1988): a backslash in a plain string is data only under it,
            // which is how the SQL guards' lexer reads it — pinned, not trusted to the server's default or the session.
            st.execute("SET LOCAL app.current_tenant = '" + tenantId + "'; SET LOCAL search_path = ''; "
                + SCS_ON);
        }
        TemporalText.utcSession(c);
    }
}

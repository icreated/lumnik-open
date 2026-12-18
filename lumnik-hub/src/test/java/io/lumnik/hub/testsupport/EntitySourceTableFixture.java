package io.lumnik.hub.testsupport;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.sql.TableLock;
import io.lumnik.hub.sql.TableLock.Ref;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;

/**
 * The physical source table a {@code kind: Entity} fixture manifest needs before
 * {@code /api/entities/apply} can compile its view — {@code EntityApplyResource} /
 * {@code EntityViewCompiler} refuses with {@code 409} otherwise (a deliberate, honest refusal,
 * not a 500). Shared by {@code ExportApplyResourceIT}, {@code ExportRegistryResourceIT} and
 * {@code ExportManifestTenantIsolationIT} — same six-statement recipe (drop, create, RLS, policy,
 * grant), differing only in the table/view name and the source columns.
 *
 * <p>The recipe runs in one transaction under a short {@code SET LOCAL lock_timeout}: the DDL needs
 * exclusive locks, and a session that still holds the table must fail the setup with SQLSTATE
 * {@code 55P03} in seconds, not stall the suite: a DDL setup once waited for the full 1800 s
 * snapshot timeout (#755); a leaked snapshot-read transaction is the leading hypothesis, not an
 * established cause. {@code SET LOCAL} ends with the transaction, so nothing leaks into the pooled admin
 * connection. Harness containment only — it bounds what a stall costs, not why it happens (#761). Its first
 * statement holds the table's build key, as {@link TestTables} does: a build an earlier apply left running is waited
 * for, never dropped under (#2531).
 */
public final class EntitySourceTableFixture {

    private static final String LOCK_TIMEOUT = "10s";

    private EntitySourceTableFixture() {}

    /** {@code viewName} is the compiled view's own name ({@code "v_" + entity name, lowercased}),
     *  dropped first so a re-run doesn't collide with a stale compile. A column is a name, {@code text}, or
     *  {@code "name type"}, e.g. {@code "amount numeric"}. */
    public static void create(AgroalDataSource adminDs, String tableName, String viewName,
                               String... columns) throws Exception {
        create(adminDs, 1L, tableName, viewName, columns);
    }

    /** {@link #create(AgroalDataSource, String, String, String...)}, recorded for {@code tenant}, the tenant that
     *  applies the Entity over it. */
    public static void create(AgroalDataSource adminDs, long tenant, String tableName, String viewName,
                               String... columns) throws Exception {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            TableLock.pollBuildsOver(c, polled -> List.of(new Ref("connector", tableName)), Duration.ofSeconds(60));
            st.execute("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT + "'");
            st.execute("DROP VIEW IF EXISTS connector.\"" + viewName + "\"");
            st.execute("DROP TABLE IF EXISTS connector." + tableName);
            StringBuilder ddl = new StringBuilder("tenant_id bigint NOT NULL");
            for (String col : columns) {
                int space = col.indexOf(' ');
                String name = space < 0 ? col : col.substring(0, space);
                String type = space < 0 ? "text" : col.substring(space + 1);
                ddl.append(", \"").append(name).append("\" ").append(type);
            }
            st.execute("CREATE TABLE connector." + tableName + " (" + ddl + ")");
            st.execute("ALTER TABLE connector." + tableName + " ENABLE ROW LEVEL SECURITY");
            st.execute("CREATE POLICY " + tableName + "_iso ON connector." + tableName
                + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
            st.execute("GRANT SELECT ON connector." + tableName + " TO lumnik_app");
            // as the hub's writers do: explicit, since no default privilege hands a table to the readonly role (V93);
            // guarded, since the plain %test container has no such role
            st.execute("DO $$ BEGIN IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lumnik_readonly') THEN "
                + "GRANT SELECT ON connector." + tableName + " TO lumnik_readonly; END IF; END $$");
            c.commit();
        }
        // as the hub's writer records a table it made, for the tenant that applies its Entity (#2023)
        RegisteredTables.register(adminDs, tenant, tableName);
    }

    /**
     * {@code table} filled with one row per {@code g} of {@code from..to}, for {@code tenant}: {@code columns} (a
     * comma-separated list) take the SQL expressions of {@code values}, which may read {@code g}.
     */
    public static void insertSeries(AgroalDataSource adminDs, long tenant, String table, String columns, String values,
                                    long from, long to) {
        EventItSupport.execSql(adminDs, "INSERT INTO connector." + table + " (tenant_id, " + columns + ") SELECT " + tenant
            + ", " + values + " FROM generate_series(" + from + ", " + to + ") g");
    }
}

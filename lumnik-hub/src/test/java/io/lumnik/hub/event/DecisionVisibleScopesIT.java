package io.lumnik.hub.event;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2294: a decision is born with the scopes that make it visible (V132), and V133 gives each decision stored before
 * its source's scopes, {@code {}} when it has none to find. Each emitter's own IT checks what it writes; this one checks
 * the database's rule and the backfill. Every case runs in one transaction that is rolled back.
 */
@QuarkusTest
class DecisionVisibleScopesIT {

    private static final String BACKFILL = "/db/migration/core/V133__decision_visible_scopes_backfill.sql";
    private static final long TENANT = 22941L;
    private static final long OTHER_TENANT = 22942L;

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Test
    void aDecisionWithoutScopesIsRefusedByTheDatabase() throws Exception {
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try {
                refused(c, () -> event(c, TENANT, "decision.x", "process:x", null));
                // scopeless is written as {}, never as nothing
                event(c, TENANT, "decision.x", "process:x", "{}");
                // an ack is not a decision, nor is any other event
                event(c, TENANT, "annotation.decision.acked", "user:7", null);
                event(c, TENANT, "data.row.changed", "it", null);
                assertThat(rows(c, "SELECT event_type || ':' || coalesce(visible_scopes::text, 'null') "
                        + "FROM core.event_outbox WHERE tenant_id = " + TENANT + " ORDER BY id"))
                    .containsExactly("decision.x:{}", "annotation.decision.acked:null", "data.row.changed:null");
            } finally {
                c.rollback();
            }
        }
    }

    @Test
    void theBackfillGivesEachStoredDecisionItsSourcesScope() throws Exception {
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try {
                // what an install held before V132: decisions without scopes, under V132's check NOT VALID
                exec(c, "ALTER TABLE core.event_outbox DROP CONSTRAINT event_outbox_decision_scopes_check");
                exec(c, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) "
                    + "VALUES (" + TENANT + ", 'dvs-proc', '-', 'ventes', 'connector.t_x', 'decision.dvs'), "
                    + "(" + OTHER_TENANT + ", 'dvs-proc', '-', 'autre', 'connector.t_x', 'decision.dvs')");
                exec(c, "INSERT INTO core.workflow_manifest (tenant_id, name, yaml_text, scope, on_table, on_column) "
                    + "VALUES (" + TENANT + ", 'dvs-wf', '-', 'achats', 'connector.t_x', 'status')");
                exec(c, "INSERT INTO connector.connector (tenant_id, name, type_id, tags) "
                    + "VALUES (" + TENANT + ", 'dvs-conn', 'csv-file', ARRAY['finance', 'ops']), "
                    + "(" + TENANT + ", 'dvs-untagged', 'csv-file', '{}'), "
                    + "(" + TENANT + ", 'dvs-deleted', 'csv-file', ARRAY['finance'])");
                exec(c, "UPDATE connector.connector SET deleted_at = now() "
                    + "WHERE tenant_id = " + TENANT + " AND name = 'dvs-deleted'");
                event(c, TENANT, "decision.dvs", "process:dvs-proc", null);
                event(c, TENANT, "decision.dormant.dvs-wf", "workflow:dvs-wf", null);
                event(c, TENANT, "decision.overdue.dvs-wf", "workflow:dvs-wf", null);
                event(c, TENANT, "decision.freshness.dvs-conn", "connector:dvs-conn", null);
                event(c, TENANT, "decision.freshness.dvs-untagged", "connector:dvs-untagged", null);
                event(c, TENANT, "decision.freshness.dvs-deleted", "connector:dvs-deleted", null);
                event(c, TENANT, "decision.dvs", "process:dvs-gone", null);
                event(c, TENANT, "decision.dvs", "process:dvs-proc", "{kept}");
                event(c, TENANT, "decision.hook-made", "system", null);
                event(c, TENANT, "data.row.changed", "process:dvs-proc", null);
                exec(c, "ALTER TABLE core.event_outbox ADD CONSTRAINT event_outbox_decision_scopes_check "
                    + "CHECK (event_type NOT LIKE 'decision.%' OR visible_scopes IS NOT NULL) NOT VALID");

                run(c, backfill());

                List<String> expected = List.of(
                    "decision.dvs:process:dvs-proc:{ventes}",
                    "decision.dormant.dvs-wf:workflow:dvs-wf:{achats}",
                    "decision.overdue.dvs-wf:workflow:dvs-wf:{achats}",
                    "decision.freshness.dvs-conn:connector:dvs-conn:{finance,ops}",
                    "decision.freshness.dvs-untagged:connector:dvs-untagged:{}",
                    "decision.freshness.dvs-deleted:connector:dvs-deleted:{finance}", // soft-deleted: its tags stay
                    "decision.dvs:process:dvs-gone:{}",                             // its source is gone
                    "decision.dvs:process:dvs-proc:{kept}",                         // a decision born with its scopes
                    "decision.hook-made:system:{}",                                 // a hook's: no source to place
                    "data.row.changed:process:dvs-proc:null");                      // not a decision
                assertThat(stored(c)).containsExactlyElementsOf(expected);
                // #2277's repair after a restore rewrites xact_id on every row: the NOT VALID check holds each
                // updated row, and no stored decision is left without scopes to trip it
                assertThat(exec(c, "UPDATE core.event_outbox SET xact_id = xact_id WHERE tenant_id = " + TENANT))
                    .isEqualTo(expected.size());

                assertThat(run(c, backfill())).as("a second run changes nothing").isZero();
                assertThat(stored(c)).containsExactlyElementsOf(expected);
            } finally {
                c.rollback();
            }
        }
    }

    private static List<String> stored(Connection c) {
        return rows(c, "SELECT event_type || ':' || source || ':' || coalesce(visible_scopes::text, 'null') "
            + "FROM core.event_outbox WHERE tenant_id = " + TENANT + " ORDER BY id");
    }

    private static void event(Connection c, long tenant, String type, String source, String scopes) {
        Jdbc.update(c, "DecisionVisibleScopesIT.event", "INSERT INTO core.event_outbox "
            + "(tenant_id, event_type, source, payload, visible_scopes, occurred_at, created_at) "
            + "VALUES (?, ?, ?, '{}'::jsonb, ?::text[], now(), now())", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, type);
                ps.setString(3, source);
                ps.setString(4, scopes);
            });
    }

    /** {@code write} fails on the check constraint (SQLSTATE 23514); the transaction carries on past it. */
    private static void refused(Connection c, Runnable write) throws SQLException {
        Savepoint sp = c.setSavepoint();
        try {
            assertThatThrownBy(write::run).satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("23514"));
        } finally {
            c.rollback(sp);
        }
    }

    private static int exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            return st.executeUpdate(sql);
        }
    }

    /** Runs a script of several statements and returns the rows they changed, all statements together. */
    private static int run(Connection c, String script) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(script);
            int changed = 0;
            do {
                if (st.getUpdateCount() > 0) changed += st.getUpdateCount();
            } while (st.getMoreResults() || st.getUpdateCount() != -1);
            return changed;
        }
    }

    private static List<String> rows(Connection c, String sql) {
        return Jdbc.query(c, "DecisionVisibleScopesIT.rows", sql, ps -> { }, rs -> rs.getString(1));
    }

    private static String backfill() throws Exception {
        try (InputStream in = DecisionVisibleScopesIT.class.getResourceAsStream(BACKFILL)) {
            assertThat(in).as(BACKFILL).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}

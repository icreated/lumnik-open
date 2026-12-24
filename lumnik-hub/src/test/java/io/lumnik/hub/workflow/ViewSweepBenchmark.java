package io.lumnik.hub.workflow;

import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Manual benchmark for #1595 — one dormancy sweep over a fused view of {@code bench.keys} documents (100,000 by
 * default), two events each, under the production posture (readonly transactional, RLS forced). Named without a
 * {@code Test}/{@code IT} suffix so no gate picks it up; it reports numbers rather than asserting a budget. Run:
 *
 * <pre>mvn verify -pl lumnik-hub -Dtest=ViewSweepBenchmark -Dsurefire.failIfNoSpecifiedTests=false -Dbench.keys=100000</pre>
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class ViewSweepBenchmark {

    @Inject WorkflowDormancySweep sweep;
    @Inject WorkflowManifestStore manifests;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private static final String EVENTS = "connector.t_viewbench_events";
    private static final String ENTITY = """
        kind: Entity
        name: ViewBenchEvent
        match: [event_id]
        scopes: [viewbench]
        sources:
          - table: t_viewbench_events
            map: { event_id: event_id, door: door, door_state: door_state, occurred_at: occurred_at }
        """;
    private static final String WORKFLOW = """
        apiVersion: apps.lumnik.io/v1
        kind: Workflow
        metadata: { name: wf-view-bench }
        spec:
          scope: viewbench
          provenance: declared
          on: { table: connector.v_viewbenchevent, column: door_state, key: door, order: occurred_at }
          dormancy: { after: 30d }
          states:
            - { code: OPEN, initial: true }
            - { code: CLOSED, terminal: true }
          transitions:
            - { from: [OPEN], to: CLOSED }
        """;

    private void sql(String... statements) throws Exception {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            for (String s : statements) st.execute(s);
        }
    }

    @Test
    void one_sweep_over_a_large_view() throws Exception {
        int n = Integer.getInteger("bench.keys", 100_000);
        sql("DROP VIEW IF EXISTS connector.v_viewbenchevent",
            "DROP TABLE IF EXISTS " + EVENTS,
            "DELETE FROM connector.dynamic_table WHERE table_name = 't_viewbench_events'",
            "CREATE TABLE " + EVENTS + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, event_id text, "
                + "door text, door_state text, occurred_at text, _ingested_at timestamptz NOT NULL DEFAULT now())",
            "INSERT INTO " + EVENTS + " (tenant_id, event_id, door, door_state, occurred_at) "
                + "SELECT 1, 'E' || i || '-' || j, 'D' || i, CASE WHEN j = 1 THEN 'OPEN' ELSE 'CLOSED' END, "
                + "'2026-10-26T10:0' || j || ':00Z' FROM generate_series(1, " + n + ") i, generate_series(1, 2) j",
            "ANALYZE " + EVENTS,
            "ALTER TABLE " + EVENTS + " ENABLE ROW LEVEL SECURITY",
            "ALTER TABLE " + EVENTS + " FORCE ROW LEVEL SECURITY",
            "CREATE POLICY tenant_isolation ON " + EVENTS
                + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)",
            // the sweep reads the entity's view on the readonly role: no default privilege hands it a table (V93)
            "GRANT SELECT ON " + EVENTS + " TO lumnik_app, lumnik_readonly",
            "DELETE FROM core.workflow_observation WHERE workflow_name = 'wf-view-bench'",
            "DELETE FROM core.workflow_manifest WHERE name = 'wf-view-bench'");
        // an Entity's sources are the tables its tenant ingests: recorded as the hub's writer records one (#2563)
        RegisteredTables.register(adminDs, 1L, "t_viewbench_events");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml").body(ENTITY).post("/api/entities/apply").then().statusCode(200);
        manifests.upsert(1L, new WorkflowManifestParser().parse(WORKFLOW), WORKFLOW, null);

        // a sweep that fails is logged and skipped: a time is printed only for one that read the view and observed
        // every document (the observations stay from the first sweep, so the pages read are each sweep's own proof)
        AtomicInteger pages = new AtomicInteger();
        sweep.afterRead(pages::incrementAndGet);
        try {
            for (int run = 1; run <= 2; run++) {
                pages.set(0);
                long t0 = System.nanoTime();
                sweep.sweepNow();
                long ms = (System.nanoTime() - t0) / 1_000_000;
                assertThat(pages.get()).as("pages sweep #%d read", run).isPositive();
                assertThat(scalar(adminDs, "SELECT count(*) FROM core.workflow_observation WHERE tenant_id = 1"
                    + " AND workflow_name = 'wf-view-bench'")).as("documents observed").isEqualTo(n);
                System.out.printf("BENCH keys=%d sweep#%d %d ms%n", n, run, ms);
            }
        } finally {
            sweep.afterRead(() -> {});
        }
    }
}

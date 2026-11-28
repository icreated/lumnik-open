package io.lumnik.hub.ask;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.AskResult;
import io.lumnik.extraction.spi.ask.Disputed;
import io.lumnik.extraction.spi.ask.MetricCitation.CitedMeasure;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.llm.spi.Analytic;
import io.lumnik.llm.spi.ChatPort;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * The disputed-row probe runs under the caller's tenant: a tenant never sees another tenant's
 * disputed records. Tenant 2 owns the dispute (control); tenant 1 holds the same key undisputed.
 * So does a metric citation's probe (#2180).
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class DisputedRowsRlsIT {

    /** A metric over the entity (#2180), by city. */
    static final String METRIC = "dsprls_city";

    @Inject AskToSqlAgent agent;
    @Inject SchemaCardStore store;
    @Inject EntitySchemaBuilder schemas;
    @Inject MetricSchemaBuilder metricSchemas;
    @Inject MetricViewCompiler metrics;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @InjectMock @Analytic ChatPort chatPort;

    private final MetricManifestParser parser = new MetricManifestParser();

    static final String MANIFEST = """
        kind: Entity
        name: DspRlsCustomer
        match: [code]
        scopes: [dsprls]
        sources:
          - table: t_dsprls_erp
            map: { code: code, city: city }
          - table: t_dsprls_crm
            map: { customer: code, town: city }
        """;

    @BeforeEach
    void seed() throws Exception {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("DROP VIEW IF EXISTS connector.\"v_dsprlscustomer\"");
            st.execute("DROP TABLE IF EXISTS connector.t_dsprls_erp");
            st.execute("DROP TABLE IF EXISTS connector.t_dsprls_crm");
            st.execute("CREATE TABLE connector.t_dsprls_erp (tenant_id bigint NOT NULL, code text, city text)");
            st.execute("CREATE TABLE connector.t_dsprls_crm (tenant_id bigint NOT NULL, customer text, town text)");
            st.execute("INSERT INTO connector.t_dsprls_erp VALUES (1,'P-1008','Lyon'), (2,'P-1008','Lyon')");
            st.execute("INSERT INTO connector.t_dsprls_crm VALUES (1,'P-1008','Lyon'), (2,'P-1008','Villeurbanne')");
            // seeded before FORCE: the owner would otherwise be bound by the policy
            for (String t : new String[] {"t_dsprls_erp", "t_dsprls_crm"}) {
                st.execute("ALTER TABLE connector." + t + " ENABLE ROW LEVEL SECURITY");
                st.execute("ALTER TABLE connector." + t + " FORCE ROW LEVEL SECURITY");
                st.execute("CREATE POLICY tenant_isolation ON connector." + t
                    + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
                st.execute("GRANT SELECT ON connector." + t + " TO lumnik_app, lumnik_readonly");
            }
        }
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(MANIFEST)
            .post("/api/entities/apply").then().statusCode(200);
        store.save(1L, "dsprls", new SchemaCard("dsprls", schemas.resolve(1L, "dsprls")));
        store.save(2L, "dsprls", new SchemaCard("dsprls", schemas.resolve(1L, "dsprls")));
    }

    @Test
    void another_tenants_disputed_record_never_appears() {
        when("SELECT COUNT(*) FROM connector.v_dsprlscustomer WHERE city = 'Lyon'", "1.");
        assertThat(agent.ask(1L, "dsprls", "Lyon ?").disputed()).isEmpty();
    }

    @Test
    void the_same_question_as_the_tenant_that_owns_the_dispute_names_it() {
        when("SELECT COUNT(*) FROM connector.v_dsprlscustomer WHERE city = 'Lyon'", "1.");
        assertThat(agent.ask(2L, "dsprls", "Lyon ?").disputed()).extracting(Disputed::key).containsExactly("P-1008");
    }

    /**
     * #2180: the metric citation's probe runs as {@code lumnik_readonly}, under the tenant's RLS, within its budget.
     * Tenant 1's row of a metric over the entity is cited, undisputed: tenant 2's dispute is not its to see, and the
     * read's own timeout is back after the probe.
     */
    @Test
    void a_metric_row_is_cited_by_a_probe_the_readonly_role_runs() {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: dsprls
              title: Customers per city
              source:
                entity: DspRlsCustomer
              by: [city]
              measures:
                customers: { count: rows }
            """.formatted(METRIC);
        assertThat(metrics.apply(parser.parse(yaml), yaml, null, 1L)).isInstanceOf(MetricApplyResult.Applied.class);
        List<SchemaCard.Table> tables = new ArrayList<>(schemas.resolve(1L, "dsprls"));
        tables.addAll(metricSchemas.resolve(1L, "dsprls"));
        store.save(1L, "dsprls", new SchemaCard("dsprls", tables));
        AtomicReference<String> probedAs = new AtomicReference<>();
        agent.afterProbesForTest(c -> probedAs.set(Jdbc.queryOne(c, "DisputedRowsRlsIT.after", "SELECT current_user "
            + "|| ' ' || current_setting('statement_timeout')", ps -> {}, rs -> rs.getString(1)).orElseThrow()));

        when("SELECT city, customers FROM " + MetricCompiler.viewName(METRIC), "Lyon: 1.");
        AskResult r = agent.ask(1L, "dsprls", "Customers per city?");

        assertThat(r.rows()).singleElement().satisfies(row -> assertThat(row).containsEntry("city", "Lyon"));
        assertThat(probedAs.get()).isEqualTo("lumnik_readonly " + AskToSqlAgent.TIMEOUT_S + "s");
        assertThat(r.metrics()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo(METRIC);
            assertThat(m.definitionVersion()).isEqualTo(1);
            assertThat(m.disputed()).as("tenant 2's dispute").isFalse();
            assertThat(m.measures()).extracting(CitedMeasure::column).containsExactly("customers");
        });

        // the city under a name of its own is cited only as the column it is read from: computed, 'Lyon' would have
        // to be a measure's value. So the origin is used; the first ask's lookup (a new view, read cold) had to
        // succeed under the read-only role, or that read would have failed
        probedAs.set(null);
        when("SELECT city AS town, customers FROM " + MetricCompiler.viewName(METRIC), "Lyon: 1.");
        AskResult renamed = agent.ask(1L, "dsprls", "Customers per city?");

        assertThat(renamed.rows()).singleElement().satisfies(row -> assertThat(row).containsEntry("town", "Lyon"));
        assertThat(probedAs.get()).isEqualTo("lumnik_readonly " + AskToSqlAgent.TIMEOUT_S + "s");
        assertThat(renamed.metrics()).as(renamed.sql()).singleElement().satisfies(m ->
            assertThat(m.measures()).extracting(CitedMeasure::column).containsExactly("customers"));
    }

    @AfterEach
    void dropTheMetric() {
        agent.afterProbesForTest(null);
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("DROP VIEW IF EXISTS " + MetricCompiler.viewName(METRIC));
            st.execute("DELETE FROM core.metric_manifest WHERE name = '" + METRIC + "'");
            st.execute("DELETE FROM core.metric_definition WHERE name = '" + METRIC + "'");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private void when(String sql, String answer) {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(sql).thenReturn(answer);
    }
}

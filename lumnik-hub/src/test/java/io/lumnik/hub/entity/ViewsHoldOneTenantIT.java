package io.lumnik.hub.entity;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2890: two tenants hold a table of one name. Read by a role row-level security does not bind, {@code lumnik_admin} or
 * the owner of the database a customer leaves with, a view gives the rows of the tenant the connection names, and none
 * without one. Before, it fused the two.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class ViewsHoldOneTenantIT {

  private static final long ONE = 1L;
  private static final long TWO = 2890L;
  private static final List<String> TABLES = List.of("t_ot_orders", "t_ot_runs", "t_ot_customers", "t_ot_probes");
  private static final List<String> ENTITIES = List.of("ot_building", "ot_lease", "ot_joined", "ot_res", "ot_runs", "ot_order");

  @Inject @DataSource("admin") AgroalDataSource adminDs;
  @Inject EntityViewCompiler entities;
  @Inject MetricViewCompiler metrics;
  @Inject MetricMaterializer materializer;
  @Inject MetricRefreshStore refreshes;

  @BeforeEach
  void twoTenants() throws Exception {
    clean();
    execSql(adminDs, "INSERT INTO identity.tenant (id, code, name, created_at, updated_at) VALUES (2890, 'ot2890', 'Two', NOW(), NOW())");
    EntitySourceTableFixture.create(adminDs, "t_ot_orders", "v_ot_order", "no", "customer", "amount numeric");
    EntitySourceTableFixture.create(adminDs, "t_ot_customers", "v_ot_customer", "code", "city");
    EntitySourceTableFixture.create(adminDs, "t_ot_runs", "v_ot_runs", "no", "amount numeric", "at timestamptz",
        "id bigserial", "_run_id uuid");
    EntitySourceTableFixture.create(adminDs, "t_ot_probes", "v_ot_probe", "no", "at timestamptz", "temp numeric", "id bigserial");
    for (String t : TABLES) RegisteredTables.register(adminDs, t, List.of(ONE, TWO));
    execSql(adminDs, "INSERT INTO connector.t_ot_orders (tenant_id, no, customer, amount) VALUES "
        + "(1, 'A', 'C', 100), (1, 'B', 'C', 50), (2890, 'A', 'C', 7000), (2890, 'Z', 'C', 1)");
    execSql(adminDs, "INSERT INTO connector.t_ot_customers (tenant_id, code, city) VALUES (1, 'C', 'Lyon'), (2890, 'C', 'Metz')");
  }

  @AfterEach
  void clean() {
    execSql(adminDs, "DELETE FROM core.entity_identity WHERE entity_type = 'ot_res'");
    MetricBuilds.drop(adminDs, "ot_m");
    for (String e : ENTITIES) {
      execSql(adminDs, "DROP VIEW IF EXISTS connector.v_" + e);
      execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = '" + e + "'");
    }
    for (String t : TABLES) {
      execSql(adminDs, "DROP TABLE IF EXISTS connector." + t);
      execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name = '" + t + "'");
    }
    execSql(adminDs, "DELETE FROM identity.tenant WHERE id = 2890");
  }

  @Test
  void aViewReadByAnAdminGivesTheTenantItNames() {
    order();

    assertThat(read("1", "SELECT no || ' ' || amount || ' ' || _conflicts FROM connector.v_ot_order ORDER BY 1"))
        .containsExactly("A 100 {}", "B 50 {}");
    assertThat(read("2890", "SELECT no || ' ' || amount FROM connector.v_ot_order ORDER BY 1")).containsExactly("A 7000", "Z 1");
    assertThat(read("", "SELECT no FROM connector.v_ot_order")).as("no tenant named: none, as under row-level security").isEmpty();
  }

  /** A lookup of the other tenant's would be a second answer for the key: no city, and a disagreement that is not one. */
  @Test
  void aLookupIsTheTenantsOwn() {
    entity("ot_joined", "match: [no]\nsources:\n  - table: t_ot_orders\n    map: { no: no, customer: customer }\n"
        + "joins:\n  - table: t_ot_customers\n    from: customer\n    to: code\n    map: { city: city }\n");

    assertThat(read("1", "SELECT no || ' ' || city || ' ' || _conflicts FROM connector.v_ot_joined ORDER BY 1"))
        .containsExactly("A Lyon {}", "B Lyon {}");
  }

  /** A lease's tenant is the customer's word, a number too: no rule of the hub's reads it. */
  @Test
  void aColumnOfTheCustomersNamedTenantIdIsNoTenant() {
    entity("ot_lease", "match: [no]\nsources:\n  - table: t_ot_orders\n    map: { no: no, amount: tenant_id }\n");
    entity("ot_building", "match: [no]\nsources:\n  - table: v_ot_lease\n    map: { no: no, tenant_id: renter }\n");

    assertThat(read("1", "SELECT no || ' ' || renter FROM connector.v_ot_building ORDER BY 1")).containsExactly("A 100", "B 50");
  }

  /** The tenant's own newest run, its own reading before and its own readings: each is ranked before the view keeps one. */
  @Test
  void theLatestReadingTheOneBeforeAndASpanAreTheTenantsOwn() {
    execSql(adminDs, "INSERT INTO connector.t_ot_runs (tenant_id, no, amount, at, _run_id) VALUES "
        + "(1, 'A', 1, '2026-07-01T10:00Z', gen_random_uuid()), (1, 'A', 2, '2026-07-01T10:20Z', gen_random_uuid()), "
        + "(2890, 'A', 8, '2026-07-01T10:05Z', gen_random_uuid()), (2890, 'A', 9, '2026-07-01T11:00Z', gen_random_uuid())");
    execSql(adminDs, "INSERT INTO connector.t_ot_probes (tenant_id, no, at, temp) VALUES (1, 'A', '2026-07-01T10:20Z', 9), "
        + "(1, 'A', '2026-07-01T10:25Z', 1), (2890, 'A', '2026-07-01T10:21Z', 1)");
    entity("ot_runs", "match: [no]\nsources:\n  - table: t_ot_runs\n    map: { no: no, amount: amount, at: at }\n"
        + "    latest_by: at\n    previous: 10m\nspans:\n  hot:\n    readings: t_ot_probes\n    on: { no: no }\n    at: at\n"
        + "    at_most: 10m\n    from: at\n    when: \"temp>5\"\n");

    assertThat(read("1", "SELECT amount || ' ' || amount_before || ' ' || hot_minutes FROM connector.v_ot_runs"))
        .containsExactly("2 1 5");
  }

  /** The two tenants resolved 'A' each on its own: the other's answer is not this one's. */
  @Test
  void aResolvedRowTakesTheTenantsOwnIdentity() {
    entity("ot_res", "sources:\n  - table: t_ot_orders\n    map: { no: no, amount: amount }\n"
        + "resolution:\n  identity: { t_ot_orders: no }\n  cascade:\n    - id: no\n      exact: { fields: [no] }\n");
    for (long tenant : List.of(ONE, TWO))
      execSql(adminDs, "INSERT INTO core.entity_identity (tenant_id, entity_type, source, source_id, entity_id, state) VALUES ("
          + tenant + ", 'ot_res', 't_ot_orders', 'A', '00000000-0000-0000-0000-00000000000" + (tenant == ONE ? 1 : 2) + "', 'resolved')");

    assertThat(read("1", "SELECT _entity_id || ' ' || amount FROM connector.v_ot_res WHERE no = 'A'"))
        .containsExactly("00000000-0000-0000-0000-000000000001 100");
  }

  /** A stored result of a shared metric: each tenant has its own points. */
  @Test
  void aStoredResultIsTheTenantsOwn() {
    order();
    String yaml = """
        apiVersion: apps.lumnik.io/v1
        kind: Metric
        metadata: { name: ot_m }
        spec:
          scope: desk
          title: Orders
          source: { entity: ot_order }
          materialize: true
          measures:
            total: { sum: amount, unit: EUR }
        """;
    metrics.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT);
    for (long tenant : List.of(ONE, TWO)) MetricBuilds.publish(adminDs, refreshes, materializer, tenant, "ot_m");

    assertThat(read("1", "SELECT trim_scale(total)::text FROM connector.metric_ot_m")).containsExactly("150");
    assertThat(read("2890", "SELECT trim_scale(total)::text FROM connector.metric_ot_m")).containsExactly("7001");
    assertThat(read("", "SELECT total::text FROM connector.metric_ot_m")).isEmpty();
  }

  private void order() {
    entity("ot_order", "match: [no]\nsources:\n  - table: t_ot_orders\n    map: { no: no, amount: amount }\n");
  }

  /** Shared: applied from the hub's own tenant, read by both. */
  private void entity(String name, String body) {
    String yaml = "kind: Entity\nname: " + name + "\nscopes: [desk]\n" + body;
    entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT);
  }

  /** {@code sql} on the admin role, which reads past row-level security, its connection naming {@code tenant}. */
  private List<String> read(String tenant, String sql) {
    return Jdbc.transaction(adminDs, "ViewsHoldOneTenantIT.read", c -> {
      Jdbc.query(c, "ViewsHoldOneTenantIT.tenant", "SELECT set_config('app.current_tenant', ?, true)",
          ps -> ps.setString(1, tenant), rs -> rs.getString(1));
      return Jdbc.query(c, "ViewsHoldOneTenantIT.read", sql, ps -> {}, rs -> rs.getString(1));
    });
  }
}

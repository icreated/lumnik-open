package io.lumnik.hub.auth;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * #2412: a Workflow whose Entity no longer holds the column it watches is not enabled, whoever enables it. A column
 * missing from the Workflow's own table is no secret: an integrator bound to the Workflow's scope, but not to every
 * scope of the Entity, is told the same refusal. Only a metric's name is kept from such a caller (#2316). Real signed
 * JWTs (NoBypassOidcProfile): a header identity cannot carry a scope binding.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class WorkflowDroppedColumnScopeIT {

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

  private static final String WORKFLOW = "wdc-suivi";

  /** The Entity as stored after an apply that dropped {@code statut}: scoped wider than the caller's binding. */
  private static final String ENTITY = """
      kind: Entity
      name: WdcCommande
      match: [commande]
      scopes: [ventes, compta]
      sources:
        - table: t_wdc_commandes
          map: { commande: commande, client: client }
      """;

  private static final String WORKFLOW_YAML = """
      apiVersion: apps.lumnik.io/v1
      kind: Workflow
      metadata: { name: wdc-suivi }
      spec:
        scope: ventes
        provenance: declared
        on: { table: connector.v_wdccommande, column: statut }
        states:
          - { code: "A", initial: true }
          - { code: "B", terminal: true }
        transitions:
          - { from: ["A"], to: "B" }
      """;

  @BeforeEach
  void seed() throws Exception {
    clean();
    try (Connection c = adminDs.getConnection()) {
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO connector.entity_manifest (name, yaml_text, scopes, "
          + "owner_tenant_id) VALUES ('wdccommande', ?, ARRAY['ventes', 'compta'], 1)")) {
        ps.setString(1, ENTITY);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO core.workflow_manifest (tenant_id, name, yaml_text, "
          + "scope, on_table, on_column, enabled) VALUES (1, ?, ?, 'ventes', 'connector.v_wdccommande', 'statut', false)")) {
        ps.setString(1, WORKFLOW);
        ps.setString(2, WORKFLOW_YAML);
        ps.executeUpdate();
      }
    }
  }

  @AfterEach
  void clean() throws Exception {
    try (Connection c = adminDs.getConnection(); var st = c.createStatement()) {
      st.execute("DELETE FROM core.workflow_manifest WHERE tenant_id = 1 AND name = '" + WORKFLOW + "'");
      st.execute("DELETE FROM connector.entity_manifest WHERE name = 'wdccommande'");
    }
  }

  @Test
  void anIntegratorBoundToTheWorkflowsScopeAloneIsRefusedTheEnable() {
    given().header("Authorization", "Bearer " + NoBypassOidcProfile.token(Set.of("lm_integrator", "scope:ventes"), null))
        .contentType("application/json").body("{\"enabled\": true}")
        .put("/api/workflows/" + WORKFLOW + "/enabled").then().statusCode(409)
        .body("error", equalTo("workflow " + WORKFLOW + " cannot be enabled: spec: 'statut' is not a column of "
            + "connector.v_wdccommande — apply it again on a column the entity's rows hold, or enable it once the "
            + "entity holds it again"));
  }
}

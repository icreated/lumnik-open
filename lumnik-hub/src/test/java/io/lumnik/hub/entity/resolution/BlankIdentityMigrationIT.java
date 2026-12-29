package io.lumnik.hub.entity.resolution;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/** V158's own statement over the crosswalk (#2789): an identity of spaces goes, unless a person decided on it. */
@QuarkusTest
class BlankIdentityMigrationIT {

  private static final long TENANT = 2_789_100L;

  @Inject @DataSource("admin") AgroalDataSource adminDs;

  @AfterEach
  void clean() {
    execSql(adminDs, "DELETE FROM core.entity_assertion WHERE tenant_id = " + TENANT);
    execSql(adminDs, "DELETE FROM core.entity_identity WHERE tenant_id = " + TENANT);
  }

  @Test
  void anIdentityOfSpacesGoesUnlessAPersonDecidedOnIt() throws Exception {
    for (String[] row : new String[][] {{"t_a", ""}, {"t_b", "   "}, {"t_c", "F-1"}, {"t_d", "  "}, {"t_e", " F-2 "}})
      execSql(adminDs, "INSERT INTO core.entity_identity (tenant_id, entity_type, source, source_id, state, decided_by, "
          + "decided_at) VALUES (" + TENANT + ", 'bk', '" + row[0] + "', '" + row[1] + "', 'unresolved_no_rule', 'automatic', now())");
    execSql(adminDs, "INSERT INTO core.entity_assertion (tenant_id, entity_type, left_identity_ref, right_identity_ref, verdict, "
        + "asserted_by) SELECT " + TENANT + ", 'bk', least(a.identity_ref, b.identity_ref), greatest(a.identity_ref, b.identity_ref), "
        + "'distinct', 'it' FROM core.entity_identity a, core.entity_identity b WHERE a.tenant_id = " + TENANT
        + " AND b.tenant_id = " + TENANT + " AND a.source = 't_c' AND b.source = 't_d'");

    execSql(adminDs, delete());

    assertThat(Jdbc.query(adminDs, "left", "SELECT source FROM core.entity_identity WHERE tenant_id = ? ORDER BY source",
        ps -> ps.setLong(1, TENANT), rs -> rs.getString(1))).containsExactly("t_c", "t_d", "t_e");
  }

  private static String delete() throws Exception {
    try (InputStream in = BlankIdentityMigrationIT.class.getResourceAsStream(
        "/db/migration/connector/V158__entity_view_form.sql")) {
      String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      return sql.substring(sql.indexOf("DELETE FROM"), sql.lastIndexOf(';'));
    }
  }
}

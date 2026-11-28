package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2203: a view read a numeric(18,8) zero as 0E-8. An export never did: it reads each cell as text and writes the
 * number plain, a zero as 0. Pinned here, so a change of reader cannot bring the exponent to the CSV.
 */
@QuarkusTest
class EntitySnapshotNumericZeroIT {

    private static final String ENTITY = """
        kind: Entity
        name: SnapshotZero2203
        match: [code]
        scopes: [sales]
        sources:
          - table: t_snapshotzero2203_erp
            map:
              cust_id: code
              amount: amount
        """;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;
    @Inject EntityRegistry registry;
    @Inject EntitySnapshotStreamer streamer;

    @Test
    void aNumericZeroIsExportedPlain_neverWithAnExponent() throws Exception {
        EntitySourceTableFixture.create(adminDs, "t_snapshotzero2203_erp", "v_snapshotzero2203",
            "cust_id", "amount numeric(18,8)");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml").body(ENTITY)
            .post("/api/entities/apply")
            .then().statusCode(200);
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO connector.t_snapshotzero2203_erp (tenant_id, cust_id, amount) "
                + "VALUES (1, 'A', 0), (1, 'B', 12.5)");
        }

        EntityManifest entity = registry.findReloadingIfMissingHubwide("SnapshotZero2203");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        QuarkusTransaction.requiringNew().run(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, 1L);
                streamer.stream(c, entity, SnapshotShape.canonical(List.of("code", "amount")), List.of("code"),
                    ExportManifest.Format.DEFAULT, out);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        String csv = out.toString(StandardCharsets.UTF_8);
        assertThat(csv.split("\r\n")).containsExactly("\"code\",\"amount\"", "\"A\",\"0\"", "\"B\",\"12.5\"");
        assertThat(csv).doesNotContain("E-");
    }
}

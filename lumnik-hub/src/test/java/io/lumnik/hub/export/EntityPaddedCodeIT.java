package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.export.format.ColumnFormatter;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.List;
import java.util.Map;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/** #2867: a CHAR column pads its codes. An Entity read and an export's filter find one by what is written on it. */
@QuarkusTest
class EntityPaddedCodeIT {

    private static final String ENTITY = """
        kind: Entity
        name: PaddedCode2867
        match: [code]
        scopes: [sales]
        sources:
          - table: t_paddedcode2867_erp
            map: { num: code, legacy: legacy, amount: amount }
        """;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;
    @Inject EntityRegistry registry;
    @Inject EntitySnapshotStreamer streamer;

    @BeforeEach
    void codes() throws Exception {
        EntitySourceTableFixture.create(adminDs, "t_paddedcode2867_erp", "v_paddedcode2867", "num", "legacy", "amount numeric");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml").body(ENTITY).post("/api/entities/apply").then().statusCode(200);
        execSql(adminDs, "INSERT INTO connector.t_paddedcode2867_erp (tenant_id, num, legacy, amount) "
            + "VALUES (1, 'A', 'K-2       ', 1000.00), (1, 'B', 'K-20', 0.0000001), (1, 'C', ' K-2', NULL)");
    }

    @ParameterizedTest
    @ValueSource(strings = {"K-2", "K-2       "})
    void an_entity_read_finds_it(String typed) {
        given().headers(TestIdentity.tenantAndUser(1)).queryParam("legacy", typed)
            .get("/api/entities/paddedcode2867")
            .then().statusCode(200).body("$", hasSize(1)).body("[0].code", equalTo("A"));
    }

    @Test
    void an_exports_filter_keeps_it() {
        assertThat(exported("K-2")).containsExactly("\"code\"", "\"A\"");
        assertThat(exported("K-2 ", "K-20")).containsExactly("\"code\"", "\"A\"", "\"B\"");
    }

    /** A number written with an exponent is that number (#2941 review), in both; past a double, it is a text nothing equals. */
    @ParameterizedTest
    @CsvSource({"1e3, A", "1000, A", "1E-7, B", "0.0000001, B", "1e999, "})
    void a_number_in_scientific_notation_finds_its_row(String amount, String code) {
        assertThat(exportedBy("amount", amount)).isEqualTo(
            code == null ? new String[] {"\"code\""} : new String[] {"\"code\"", "\"" + code + "\""});
        given().headers(TestIdentity.tenantAndUser(1)).queryParam("amount", amount).get("/api/entities/paddedcode2867")
            .then().statusCode(200).body("code", equalTo(code == null ? List.of() : List.of(code)));
    }

    private String[] exported(String... kept) {
        return exportedBy("legacy", kept);
    }

    private String[] exportedBy(String column, String... kept) {
        EntityManifest entity = registry.findReloadingIfMissingHubwide("PaddedCode2867");
        SnapshotShape shape = new SnapshotShape(List.of("code"), List.of("code"), List.of(ColumnFormatter.IDENTITY),
            List.of(new ExportManifest.Filter(column, List.of(kept))), Map.of());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        QuarkusTransaction.requiringNew().run(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, 1L);
                streamer.stream(c, entity, shape, List.of("code"), ExportManifest.Format.DEFAULT, out);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        return out.toString(StandardCharsets.UTF_8).split("\r\n");
    }
}

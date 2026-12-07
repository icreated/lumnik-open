package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** #2287: whether a row Process's table keeps a row's identity across a change — what « entry » can promise. */
@QuarkusTest
class RowIdentityIT {

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private static final String CONNECTOR = "3a0c5b1e-2292-4000-8000-000000000001";
    private static final String CSV = "3a0c5b1e-2292-4000-8000-000000000002";

    @BeforeEach
    @AfterEach
    void clean() {
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_rid_keyed, connector.t_rid_keyless, connector.\"t_RID_Upper\"");
        execSql(adminDs, "DELETE FROM connector.connector WHERE id IN ('" + CONNECTOR + "', '" + CSV + "')");
        execSql(adminDs, "DELETE FROM connector.hybrid_table WHERE table_name LIKE 'rid\\_%'");
    }

    private RowIdentity of(long tenant, String table, boolean entityView) {
        return Jdbc.transaction(adminDs, "RowIdentityIT.of", c -> {
            return RowIdentity.of(c, tenant, table, entityView);
        });
    }

    /** One endpoint of tenant 1, of a connector of {@code type}, its config as stored; no run, no table. */
    private void declared(String type, String endpointConfig) {
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config) VALUES ('" + CONNECTOR
            + "', 1, 'rid', '" + type + "', '{}'::jsonb)");
        execSql(adminDs, "INSERT INTO connector.connector_endpoint (connector_id, tenant_id, name, path, config) VALUES ('"
            + CONNECTOR + "', 1, 'e', '/', '" + endpointConfig + "'::jsonb)");
    }

    @Test
    void aDynamicTableWithItsKeyIndexIsDeclaredForThatTenantOnly() {
        execSql(adminDs, "CREATE TABLE connector.t_rid_keyed (id bigserial PRIMARY KEY, tenant_id bigint, _source text, "
            + "_row_hash text, num text)");
        // as SourceKeyIndex builds it: <table>_key_<tenant>, partial on the tenant's rows of its source
        execSql(adminDs, "CREATE UNIQUE INDEX t_rid_keyed_key_1 ON connector.t_rid_keyed (num) "
            + "WHERE tenant_id = 1 AND _source = 'erp'");
        assertThat(of(1, "connector.t_rid_keyed", false)).isEqualTo(RowIdentity.DECLARED_KEY);
        assertThat(of(2, "connector.t_rid_keyed", false)).as("another tenant's key index does not count")
            .isEqualTo(RowIdentity.ROW_VERSION);
    }

    /** #2287 code review: a table name PostgreSQL would fold is found as written. */
    @Test
    void aTableNamedWithCapitalsKeepsItsDeclaredKey() {
        execSql(adminDs, "CREATE TABLE connector.\"t_RID_Upper\" (id bigserial PRIMARY KEY, tenant_id bigint, _source text, num text)");
        execSql(adminDs, "CREATE UNIQUE INDEX \"t_RID_Upper_key_1\" ON connector.\"t_RID_Upper\" (num) WHERE tenant_id = 1");
        assertThat(of(1, "connector.t_RID_Upper", false)).isEqualTo(RowIdentity.DECLARED_KEY);
    }

    @Test
    void aDynamicTableWithoutAKeyIsRowVersion() {
        execSql(adminDs, "CREATE TABLE connector.t_rid_keyless (id bigserial PRIMARY KEY, tenant_id bigint, _row_hash text, "
            + "num text)");
        assertThat(of(1, "connector.t_rid_keyless", false)).isEqualTo(RowIdentity.ROW_VERSION);
    }

    /** #2292: the case the issue promises — a hybrid target declared, never written, by no tenant yet. */
    @Test
    void aHybridTargetDeclaredButNeverWrittenIsDeclared() {
        declared("rest-generic", "{\"target\":{\"table\":\"ext.rid_never\",\"unique_key\":\"id\"}}");
        assertThat(of(1, "ext.rid_never", false)).isEqualTo(RowIdentity.DECLARED_KEY);
        assertThat(of(2, "ext.rid_never", false)).as("another tenant's declaration does not count")
            .isEqualTo(RowIdentity.ROW_VERSION);
    }

    /** #2292: pk_columns is required on jdbc-generic, so its table is keyed before its first run. */
    @Test
    void aJdbcEndpointNotYetRunIsDeclared() {
        declared("jdbc-generic", "{\"name\":\"rid_jdbc\",\"pk_columns\":[\"num\"]}");
        assertThat(of(1, "connector.t_rid_jdbc", false)).isEqualTo(RowIdentity.DECLARED_KEY);
    }

    /** #2292 code review: a key is the table's only when every writer of the tenant writes by one. */
    @Test
    void aTableAlsoWrittenWithoutAKeyIsRowVersion() {
        declared("jdbc-generic", "{\"name\":\"rid_mixed\",\"pk_columns\":[\"num\"]}");
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config) VALUES ('" + CSV
            + "', 1, 'rid-csv', 'csv-file', '{}'::jsonb)");
        execSql(adminDs, "INSERT INTO connector.connector_endpoint (connector_id, tenant_id, name, path, config) VALUES ('"
            + CSV + "', 1, 'e', '/', '{\"name\":\"rid_mixed\"}'::jsonb)");
        assertThat(of(1, "connector.t_rid_mixed", false)).isEqualTo(RowIdentity.ROW_VERSION);
    }

    /** #2292: a csv full refresh sees a document come back, but writes it as a new row: no key. */
    @Test
    void aCsvFullRefreshIsNotAKey() {
        declared("csv-file", "{\"name\":\"rid_csv\",\"transport\":\"local\",\"path\":\"rid.csv\"}");
        assertThat(of(1, "connector.t_rid_csv", false)).isEqualTo(RowIdentity.ROW_VERSION);
    }

    /** #2292: a hybrid table the hub made is keyed for every tenant, whoever wrote it first. */
    @Test
    void aRecordedHybridTableIsDeclaredForEveryTenant() {
        execSql(adminDs, "INSERT INTO connector.hybrid_table (table_schema, table_name) VALUES ('ext', 'rid_rec')");
        assertThat(of(1, "ext.rid_rec", false)).isEqualTo(RowIdentity.DECLARED_KEY);
        assertThat(of(2, "ext.rid_rec", false)).isEqualTo(RowIdentity.DECLARED_KEY);
    }

    @Test
    void anEntityViewIsItsMatchKey() {
        assertThat(of(1, "connector.v_anything", true)).isEqualTo(RowIdentity.ENTITY_KEY);
    }
}

package io.lumnik.hub.entity;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2164: {@code _changed_run_id} is the hub's write provenance of a REST table, never a fact of its source. An Entity
 * that maps it on a table the hybrid writer made is refused at the preflight, whoever applies it: a tenant, or the hub
 * (a shared manifest, which reads tables whole). A {@code t_*} table keeps the right to a genuine source column of that
 * name: the rule follows the table's kind, which only the preflight knows.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class EntityRunProvenanceMapIT {

    private static final String REFUSAL = " table rp_rest: _changed_run_id is the hub's write provenance of a REST "
        + "table, not a source column";

    @Inject EntityViewCompiler compiler;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    void tables() {
        clean();
        exec("CREATE TABLE connector.rp_rest (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, external_id text, "
                + "code text, ville text, _changed_run_id uuid)",
            "INSERT INTO connector.hybrid_table (table_schema, table_name) VALUES ('connector', 'rp_rest')",
            "CREATE TABLE connector.t_rp_dyn (id bigserial PRIMARY KEY, _run_id uuid, tenant_id bigint NOT NULL, "
                + "code text, _changed_run_id text)",
            "GRANT SELECT ON connector.rp_rest, connector.t_rp_dyn TO lumnik_app");
        RegisteredTables.register(adminDs, 1L, "rp_rest");
        RegisteredTables.register(adminDs, 1L, "t_rp_dyn");
    }

    @AfterEach
    void clean() {
        exec("DROP VIEW IF EXISTS connector.v_rpsource, connector.v_rplookup, connector.v_rpdyn",
            "DROP TABLE IF EXISTS connector.rp_rest, connector.t_rp_dyn",
            "DELETE FROM connector.hybrid_table WHERE table_schema = 'connector' AND table_name = 'rp_rest'",
            "DELETE FROM connector.dynamic_table WHERE table_name IN ('rp_rest', 't_rp_dyn')",
            "DELETE FROM connector.entity_manifest WHERE name IN ('rpsource', 'rplookup', 'rpdyn')");
    }

    private static final String SOURCE = """
        kind: Entity
        name: RpSource
        match: [code]
        sources:
          - table: rp_rest
            map: { code: code, _changed_run_id: provenance }
        """;

    private static final String LOOKUP = """
        kind: Entity
        name: RpLookup
        match: [code]
        sources:
          - table: t_rp_dyn
            map: { code: code }
        joins:
          - table: rp_rest
            from: code
            to: code
            map: { _changed_run_id: provenance }
        """;

    @Test
    void a_source_mapping_the_run_provenance_of_a_rest_table_is_refused() {
        assertThatThrownBy(() -> apply(SOURCE, 1L)).hasMessage("source" + REFUSAL);
        assertThat(stored("rpsource")).isFalse();
    }

    @Test
    void a_lookup_mapping_it_is_refused_too() {
        assertThatThrownBy(() -> apply(LOOKUP, 1L)).hasMessage("lookup" + REFUSAL);
        assertThat(stored("rplookup")).isFalse();
    }

    /** The hub's own manifests skip the per-tenant registration check; this one they do not. */
    @Test
    void a_manifest_the_hub_applies_is_refused_the_same() {
        assertThatThrownBy(() -> apply(SOURCE, DeploymentTenancy.HUBADMIN_TENANT)).hasMessage("source" + REFUSAL);
    }

    @Test
    void the_apply_door_answers_400_naming_the_column() {
        given().config(YamlBody.CONFIG)
            .headers(TestIdentity.tenantAndUser(1))
            .contentType("application/yaml").body(SOURCE)
            .post("/api/entities/apply")
            .then().statusCode(400)
            .body("error", Matchers.equalTo("source" + REFUSAL));
    }

    @Test
    void a_dynamic_table_column_of_that_name_maps() {
        assertThat(apply("""
            kind: Entity
            name: RpDyn
            match: [code]
            sources:
              - table: t_rp_dyn
                map: { code: code, _changed_run_id: provenance }
            """, 1L)).isInstanceOf(ScopeGuardedUpsert.Applied.class);
        assertThat(scalar(adminDs, "SELECT count(*) FROM pg_attribute WHERE attrelid = "
            + "'connector.v_rpdyn'::regclass AND attname = 'provenance'")).isOne();
    }

    private ScopeGuardedUpsert apply(String yaml, long tenant) {
        return compiler.apply(new EntityManifestParser().parse(yaml), yaml, null, tenant);
    }

    private boolean stored(String name) {
        return scalar(adminDs, "SELECT count(*) FROM connector.entity_manifest WHERE name = '" + name + "'") > 0;
    }

    private void exec(String... sql) {
        for (String s : sql) execSql(adminDs, s);
    }
}

package io.lumnik.hub.workflow.entry;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.nullValue;

/**
 * #2232: the apply door of a Workflow with entries (export-on-workflow-entry spec §5, §8, §14).
 */
@QuarkusTest
class WorkflowEntriesApplyIT {

    static final String TENANT = "7311";
    static final String TABLE = "t_entries_apply_it";
    private static final UUID CONNECTOR = UUID.fromString("00000000-0000-0000-0000-000000007311");
    private static final UUID ENDPOINT = UUID.fromString("00000000-0000-0000-0000-000000007312");

    static final String YAML = """
        apiVersion: apps.lumnik.io/v1
        kind: Workflow
        metadata: { name: loading }
        spec:
          scope: logistics
          provenance: declared
          on: { table: connector.%s, column: status, key: loading_no }
          states:
            - { code: PREPARING, initial: true }
            - { code: READY, aliases: [Prêt] }
            - { code: SHIPPED, terminal: true }
          transitions:
            - { from: [PREPARING], to: READY }
            - { from: [READY], to: SHIPPED }
          entries:
            - { name: ready-to-ship, states: [READY, SHIPPED] }
        """.formatted(TABLE);

    @Inject SchemaCardStore cards;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    static RequestSpecification asIntegrator() {
        return given().config(YamlBody.CONFIG).header("X-Tenant-ID", TENANT).header("X-User-ID", "1");
    }

    @BeforeEach
    void scope() {
        clean();
        cards.save(Long.parseLong(TENANT), "registry", new SchemaCard("logistics", List.of()));
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.workflow_entry_watch WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM core.workflow_entry_counter WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM core.workflow_manifest WHERE tenant_id = " + TENANT);
        execSql(adminDs, "DELETE FROM connector.connector_endpoint WHERE id = '" + ENDPOINT + "'");
        execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + CONNECTOR + "'");
        execSql(adminDs, "DROP TRIGGER IF EXISTS it2232_refuse ON core.workflow_entry_watch");
        execSql(adminDs, "DROP FUNCTION IF EXISTS core.it2232_refuse()");
        execSql(adminDs, "DROP TABLE IF EXISTS connector." + TABLE);
    }

    private static final String NEW_DEFINITION =
        "entry ready-to-ship: new definition — documents already inside are its starting point, not news";
    private static final String ALIAS_FIRST = "entry ready-to-ship: a document holding a value no state declares "
        + "enters only after it has been seen outside — declare it as an alias first";

    private ValidatableResponse apply(String yaml) {
        return asIntegrator().contentType("application/yaml").body(yaml).when().post("/api/workflows/apply").then();
    }

    private String watchColumn(String column) {
        return Jdbc.queryOne(adminDs, "watch", "SELECT " + column
                + "::text FROM core.workflow_entry_watch WHERE tenant_id = ? AND workflow_name = 'loading' "
                + "AND entry_name = 'ready-to-ship'", ps -> ps.setLong(1, Long.parseLong(TENANT)), rs -> rs.getString(1))
            .orElse(null);
    }

    @Test
    void a_first_apply_starts_an_epoch_and_says_so() {
        apply(YAML).statusCode(200).body("warnings", hasItem(NEW_DEFINITION));
        assertThat(watchColumn("state")).isEqualTo("UNKNOWN");
        assertThat(watchColumn("baseline_cause")).isEqualTo("a new entry");
    }

    @Test
    void an_identical_reapply_keeps_the_watch() {
        apply(YAML).statusCode(200);
        execSql(adminDs, "UPDATE core.workflow_entry_watch SET state = 'OBSERVING' WHERE tenant_id = " + TENANT);
        String before = watchColumn("updated_at");
        apply(YAML).statusCode(200).body("warnings", nullValue());
        assertThat(watchColumn("updated_at")).isEqualTo(before);
        assertThat(watchColumn("state")).isEqualTo("OBSERVING");
    }

    @Test
    void a_changed_entry_starts_an_epoch_and_warns() {
        apply(YAML).statusCode(200);
        execSql(adminDs, "UPDATE core.workflow_entry_watch SET state = 'OBSERVING' WHERE tenant_id = " + TENANT);
        apply(YAML.replace("{ code: PREPARING, initial: true }", "{ code: PREPARING, initial: true, aliases: [Prep] }"))
            .statusCode(200).body("warnings", hasItem(NEW_DEFINITION));
        assertThat(watchColumn("state")).isEqualTo("UNKNOWN");
        assertThat(watchColumn("baseline_cause"))
            .isEqualTo("the entry's definition changed");
    }

    @Test
    void an_undeclared_value_adds_the_alias_warning() {
        execSql(adminDs, "CREATE TABLE connector." + TABLE + " (id BIGSERIAL PRIMARY KEY, tenant_id BIGINT NOT NULL, "
            + "loading_no TEXT, status TEXT)");
        execSql(adminDs, "INSERT INTO connector." + TABLE + " (tenant_id, loading_no, status) VALUES (" + TENANT
            + ", '42', 'Prët')");
        apply(YAML).statusCode(200).body("warnings", hasItems(NEW_DEFINITION, ALIAS_FIRST));
    }

    @Test
    void a_removed_entry_drops_its_watch_keeps_its_counter() {
        apply(YAML).statusCode(200);
        execSql(adminDs, "INSERT INTO core.workflow_entry_counter (tenant_id, workflow_name, entry_name, doc_digest, "
            + "last_seq) VALUES (" + TENANT + ", 'loading', 'ready-to-ship', 'd42', 1)");
        apply(YAML.replace("  entries:\n    - { name: ready-to-ship, states: [READY, SHIPPED] }\n", ""))
            .statusCode(200);
        assertThat(watchColumn("state")).isNull();
        assertThat(Jdbc.exists(adminDs, "counter",
            "SELECT 1 FROM core.workflow_entry_counter WHERE tenant_id = ? AND doc_digest = 'd42'",
            ps -> ps.setLong(1, Long.parseLong(TENANT)))).isTrue();
    }

    @Test
    void the_apply_writes_manifest_and_watch_together() {
        execSql(adminDs, "CREATE FUNCTION core.it2232_refuse() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
            + "RAISE EXCEPTION 'refused by the test'; END $$");
        execSql(adminDs, "CREATE TRIGGER it2232_refuse BEFORE INSERT ON core.workflow_entry_watch "
            + "FOR EACH ROW EXECUTE FUNCTION core.it2232_refuse()");
        apply(YAML).statusCode(500);
        assertThat(Jdbc.exists(adminDs, "manifest",
            "SELECT 1 FROM core.workflow_manifest WHERE tenant_id = ? AND name = 'loading'",
            ps -> ps.setLong(1, Long.parseLong(TENANT)))).as("the upsert rolled back with the watch").isFalse();
    }

    /** A csv-file connector named {@code loading} writing {@code TABLE} from {@code path}. */
    private void csvWriter(String path) {
        execSql(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id, config) VALUES ('" + CONNECTOR
            + "', " + TENANT + ", 'loading', 'csv-file', '{\"transport\":{\"kind\":\"local\",\"path\":\"" + path
            + "\"}}'::jsonb)");
        execSql(adminDs, "INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) "
            + "VALUES ('" + ENDPOINT + "', '" + CONNECTOR + "', " + TENANT + ", 'default', '/', '{\"name\":\""
            + TABLE.substring(2) + "\"}'::jsonb)");
    }

    @Test
    void an_entry_on_a_table_a_glob_csv_writes_is_refused_naming_it() {
        csvWriter("in/*.csv");
        asIntegrator().contentType("application/yaml").body(YAML)
            .when().post("/api/workflows/apply")
            .then().statusCode(400)
            .body("error", equalTo("spec.entries: endpoint 'loading/default' writes connector." + TABLE
                + " without seeing a document come back (reads several files, or a remote one not declared a snapshot, without a key)"
                + " — declare a key on it, read one local file, or declare one remote file refresh.snapshot (a full refresh)"));
    }

    @Test
    void an_entry_on_a_full_refresh_csv_is_applied() {
        csvWriter("in/loading.csv");
        asIntegrator().contentType("application/yaml").body(YAML)
            .when().post("/api/workflows/apply")
            .then().statusCode(200);
    }

    @Test
    void the_apply_answers_with_each_entry_and_its_state() {
        apply(YAML).statusCode(200)
            .body("entries[0].name", equalTo("ready-to-ship"))
            .body("entries[0].states", equalTo(List.of("READY", "SHIPPED")))
            .body("entries[0].state", equalTo("UNKNOWN"));
    }

    @Test
    void the_list_says_an_entry_is_suspended_and_why() {
        apply(YAML).statusCode(200);
        execSql(adminDs, "UPDATE core.workflow_entry_watch SET state = 'SUSPENDED', reason = 'a writer without a key' "
            + "WHERE tenant_id = " + TENANT);
        asIntegrator().when().get("/api/workflows").then().statusCode(200)
            .body("find { it.name == 'loading' }.entries[0].name", equalTo("ready-to-ship"))
            .body("find { it.name == 'loading' }.entries[0].state", equalTo("SUSPENDED"))
            .body("find { it.name == 'loading' }.entries[0].reason", equalTo("a writer without a key"));
    }

    /** A stored manifest that no longer parses can still be switched on, as before #2232 (code review). */
    @Test
    void a_manifest_that_no_longer_parses_can_still_be_enabled() {
        execSql(adminDs, "INSERT INTO core.workflow_manifest (tenant_id, name, yaml_text, scope, on_table, on_column, "
            + "enabled) VALUES (" + TENANT + ", 'loading', 'not: [a workflow', 'logistics', 'connector." + TABLE
            + "', 'status', false)");
        asIntegrator().contentType("application/json").body("{\"enabled\":true}")
            .when().put("/api/workflows/loading/enabled").then().statusCode(200);
        assertThat(Jdbc.exists(adminDs, "enabled", "SELECT 1 FROM core.workflow_manifest WHERE tenant_id = ? "
            + "AND name = 'loading' AND enabled", ps -> ps.setLong(1, Long.parseLong(TENANT)))).isTrue();
    }
}

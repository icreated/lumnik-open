package io.lumnik.hub.api.connector;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.PromotedColumn;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.SqlType;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbWriter;
import io.lumnik.hub.connector.transport.TestDirFileSourceFactory;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * #2854: a connector starts writing a hybrid table only when it carries the scopes of the connectors that already write
 * it. Otherwise it replaces rows its scope may not touch, takes the table out of the other scope's views, and its
 * deletion takes those rows. Judged before the table changes, and already at {@code lm apply}.
 */
@QuarkusTest
class HybridTableWriterScopesIT {

    private static final long TENANT = 1L;

    @Inject HybridJsonbWriter writer;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final List<UUID> connectors = new ArrayList<>();
    /** The endpoint each connector writes the table through, said by a tenant-wide caller. */
    private final Map<UUID, UUID> own = new HashMap<>();
    private final String id = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private String table;

    @BeforeEach
    void names() {
        table = "ext.ws_" + id;
    }

    @AfterEach
    void drop() {
        for (String t : List.of(table, "connector.t_ws_" + id)) {
            execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_schema || '.' || table_name = '" + t + "'");
            execSql(adminDs, "DROP TABLE IF EXISTS " + t);
            execSql(adminDs, "DELETE FROM connector.hybrid_table WHERE table_schema || '.' || table_name = '" + t + "'");
        }
        for (UUID c : connectors) execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + c + "'");
        execSql(adminDs, "DELETE FROM connector.connector WHERE name LIKE 'ws-%" + id + "'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ext.ws_", "connector.t_ws_"})
    void a_new_writer_lacking_another_writers_scope_is_refused_and_changes_nothing(String prefix) {
        table = prefix + id;
        write(connector("other"), "k1", 10);
        UUID desk = connector("desk");

        assertThatThrownBy(() -> write(desk, "k1", 99, column("added")))
            .hasMessageContaining(table + " is already written by a connector outside the scopes of 'ws-desk-2-" + id + "'")
            .hasMessageNotContaining("ws-other");

        assertThat(amount("k1")).as("the other scope's row").isEqualTo(10L);
        assertThat(scalar(adminDs, "SELECT count(*) FROM pg_attribute WHERE attrelid = '" + table + "'::regclass "
            + "AND attname = 'added'")).as("no column added for a refused writer").isZero();
        assertThat(writers()).isEqualTo(1L);
    }

    /** The scopes a new writer needs, against those of the one in place. A writer without scopes has none to lack. */
    @ParameterizedTest(name = "in place [{0}], new [{1}]: {2}")
    @CsvSource({"a,a,true", "a,a+b,true", "a+b,a,false", "a,b,false", "a,,false", ",a,true", ",,true"})
    void a_new_writer_carries_every_scope_of_the_one_in_place(String inPlace, String arriving, boolean allowed) {
        write(connector(tags(inPlace)), "k1", 10);
        UUID next = connector(tags(arriving));

        if (allowed) {
            assertThatCode(() -> write(next, "k1", 11)).doesNotThrowAnyException();
            assertThat(amount("k1")).isEqualTo(11L);
        } else {
            assertThatThrownBy(() -> write(next, "k1", 11)).hasMessageContaining("is already written by a connector");
            assertThat(amount("k1")).isEqualTo(10L);
        }
    }

    /**
     * #2931 review: the first write has no caller, so it asks what the last one to say what its endpoint writes could. A say
     * on another endpoint of the connector is none on this one, and one on another table is no leave to write this one.
     */
    @ParameterizedTest(name = "this endpoint bound: {0}, the other: {1}, this one names: {2}")
    @CsvSource({"true, false, this, false", "false, true, this, true", "false, false, ext.elsewhere, false", "false, false, , false"})
    void a_first_write_asks_what_the_last_caller_could(boolean bound, boolean other, String named, boolean allowed) {
        UUID mine = connector("desk");
        UUID endpoint = endpoint(mine, "a", "this".equals(named) ? table : named, bound);
        endpoint(mine, "b", table, other);
        write(connector(), "k1", 10);

        if (allowed) assertThatCode(() -> write(mine, endpoint, "k1", 11)).doesNotThrowAnyException();
        else assertThatThrownBy(() -> write(mine, endpoint, "k1", 11)).hasMessageContaining("is already written by a connector");
        assertThat(amount("k1")).isEqualTo(allowed ? 11L : 10L);
    }

    /** A sharing in place before the rule keeps working, its scopes moved apart since or not. */
    @Test
    void a_writer_already_recorded_keeps_writing() {
        UUID first = connector("a");
        UUID second = connector("a");
        write(first, "k1", 10);
        write(second, "k2", 20);
        execSql(adminDs, "UPDATE connector.connector SET tags = ARRAY['b'] WHERE id = '" + second + "'");

        // a new column: the table and its writers are looked at again, as by a hub that has just started
        assertThatCode(() -> write(second, "k2", 21, column("added"))).doesNotThrowAnyException();
    }

    /** Another tenant's writer of the same name is not this tenant's: its rows are apart (RLS), and nothing says it exists. */
    @Test
    void another_tenants_writer_refuses_nothing() {
        write(connector("other"), "k1", 10);
        execSql(adminDs, "UPDATE connector.dynamic_table SET tenant_id = 2 WHERE table_name = 'ws_" + id + "'");
        execSql(adminDs, "UPDATE connector.connector SET tenant_id = 2 WHERE id = '" + connectors.getFirst() + "'");

        assertThatCode(() -> write(connector("desk"), "k2", 20)).doesNotThrowAnyException();
    }

    @Test
    void lm_apply_says_it_before_any_run() {
        write(connector("other"), "k1", 10);

        apply("ws-new-" + id, "[desk]").statusCode(400)
            .body("error", containsString(table + " is already written by a connector outside the scopes of 'ws-new-" + id + "'"))
            .body("error", containsString("target.table"))
            .body("error", not(containsString("ws-other")));
        assertThat(scalar(adminDs, "SELECT count(*) FROM connector.connector WHERE name = 'ws-new-" + id + "'"))
            .as("nothing is stored").isZero();

        apply("ws-new-" + id, "[other, desk]").statusCode(200);
    }

    /** A one-shot named after the table is a writer like another, and refused before its connector is stored. */
    @Test
    void a_one_shot_of_another_scope_is_refused_and_leaves_no_connector() {
        write(connector("other"), "k1", 10);

        given().headers(TestIdentity.tenantAndUser(TENANT))
            .multiPart("file", "ws.csv", "amount\n5\n".getBytes(StandardCharsets.UTF_8), "text/csv")
            .multiPart("name", "ws_" + id).multiPart("scope", "desk")
            .post("/api/platform/sources/csv/ingest").then().statusCode(400)
            .body("error", containsString(table + " is already written by a connector"));

        assertThat(scalar(adminDs, "SELECT count(*) FROM connector.connector WHERE name = 'ws_" + id + "'")).isZero();
        assertThat(scalar(adminDs, "SELECT count(*) FROM " + table)).isEqualTo(1L);
    }

    /** A folder is judged whole: refused at its second file, it would leave the first one loaded. */
    @Test
    void a_folder_with_one_table_out_of_scope_loads_nothing(@TempDir Path dir) throws Exception {
        write(connector("other"), "k1", 10);
        Files.writeString(dir.resolve("a" + id + ".csv"), "amount\n1\n");
        Files.writeString(dir.resolve("ws_" + id + ".csv"), "amount\n5\n");

        given().headers(TestIdentity.tenantAndUser(TENANT))
            .multiPart("transport", "{\"kind\":\"" + TestDirFileSourceFactory.KIND + "\",\"path\":\"" + dir + "/*.csv\"}")
            .multiPart("scope", "desk")
            .post("/api/platform/sources/csv/ingest").then().statusCode(400)
            .body("error", containsString("ws_" + id + ".csv: " + table + " is already written by a connector"))
            .body("error", containsString("Nothing of the folder was loaded"));

        assertThat(scalar(adminDs, "SELECT count(*) FROM connector.connector WHERE name IN ('a" + id + "', 'ws_" + id + "')")).isZero();
    }

    /** Re-applying a connector that writes the table already asks nothing: it is one of its writers. */
    @Test
    void a_reapply_of_a_recorded_writer_passes() {
        apply("ws-mine-" + id, "[desk]").statusCode(200);
        UUID mine = Jdbc.queryOne(adminDs, "id", "SELECT id FROM connector.connector WHERE name = 'ws-mine-" + id + "'",
            ps -> { }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        write(mine, "k1", 10);
        UUID other = connector("desk");
        write(other, "k2", 20);
        execSql(adminDs, "UPDATE connector.connector SET tags = ARRAY['other'] WHERE id = '" + other + "'");

        apply("ws-mine-" + id, "[desk]").statusCode(200);
    }

    private ValidatableResponse apply(String name, String scopes) {
        return given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT)).contentType("application/yaml")
            .body("""
                apiVersion: connectors.lumnik.io/v1
                kind: Connector
                metadata: { name: %s, connector_type: rest-generic, scopes: %s }
                spec:
                  base_url: "http://127.0.0.1:9"
                  endpoints:
                    - id: rows
                      method: GET
                      path: /rows
                      pagination: { kind: none, response_path: "$" }
                      target:
                        table: %s
                        unique_key: $.id
                        promote: [{ name: amount, path: $.amount, type: bigint }]
                """.formatted(name, scopes, table))
            .post("/api/platform/connectors/apply").then().log().ifError();
    }

    private static String[] tags(String joined) {
        return joined == null ? new String[0] : joined.split("\\+");
    }

    private UUID connector(String... tags) {
        UUID connector = UUID.randomUUID();
        connectors.add(connector);
        String name = "ws-" + (tags.length == 0 ? "none" : String.join("-", tags)) + "-" + connectors.size() + "-" + id;
        Jdbc.update(adminDs, "connector", "INSERT INTO connector.connector (id, tenant_id, name, type_id, tags) "
            + "VALUES (?, ?, ?, 'rest-generic', ?)", ps -> {
                ps.setObject(1, connector);
                ps.setLong(2, TENANT);
                ps.setString(3, name);
                ps.setArray(4, ps.getConnection().createArrayOf("text", tags));
            });
        return connector;
    }

    private UUID endpoint(UUID connector, String name, String target, boolean bound) {
        UUID endpoint = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector_endpoint (id, tenant_id, connector_id, name, path, config, scope_bound) VALUES ('"
            + endpoint + "', 1, '" + connector + "', '" + name + "', '/', '" + (target == null ? "{}" : "{\"target\":{\"table\":\"" + target + "\"}}") + "'::jsonb, " + bound + ")");
        return endpoint;
    }

    private static PromotedColumn column(String name) {
        return new PromotedColumn(name, "$." + name, SqlType.BIGINT, Optional.empty());
    }

    private void write(UUID connector, String key, int amount, PromotedColumn... more) {
        write(connector, own.computeIfAbsent(connector, c -> endpoint(c, "own", table, false)), key, amount, more);
    }

    private void write(UUID connector, UUID endpoint, String key, int amount, PromotedColumn... more) {
        List<PromotedColumn> promote = new ArrayList<>(List.of(column("amount")));
        promote.addAll(List.of(more));
        HybridJsonbSpec spec = new HybridJsonbSpec(table, "$.id", promote);
        Map<String, Object> system = new HashMap<>(Map.of("_row_hash", key + "-" + amount, "_run_id", UUID.randomUUID()));
        runInTxAsSystem(utx, () -> writer.write(spec, List.of(Map.of("id", key, "amount", amount)), List.of(system),
            TENANT, connector, endpoint));
    }

    private long amount(String key) {
        return scalar(adminDs, "SELECT amount FROM " + table + " WHERE external_id = '" + key + "'");
    }

    private long writers() {
        return scalar(adminDs, "SELECT count(*) FROM connector.dynamic_table WHERE table_schema || '.' || table_name = '"
            + table + "'");
    }
}

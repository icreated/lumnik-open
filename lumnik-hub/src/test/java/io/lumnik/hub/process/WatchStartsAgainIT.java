package io.lumnik.hub.process;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * #2858: a Process takes a new starting point when what it watches is no longer what it read: its Entity applied again with
 * another source, column or join, its table deleted with the connector.
 */
@QuarkusTest
class WatchStartsAgainIT {

    @Inject ConnectorEngine engine;
    @InjectSpy ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject DynamicTableRegistry tables;
    @Inject ProcessConsumer consumer;
    @Inject RowBaseline baseline;
    @Inject TransactionSynchronizationRegistry transactions;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @TempDir Path dir;

    private final String id = Long.toString(System.nanoTime(), 36);
    private final String stock = "t_again_stock_" + id;
    private int stamp;

    @BeforeEach
    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name = 'again'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = 'decision.again'");
    }

    /** A costs 100 in the catalogue and 1 net: inside by the first definition, outside by the second. */
    @Test
    void another_column_under_the_same_name_is_another_state() throws Exception {
        UUID connector = connector();
        file(connector, "k,catalog,net", "A,100,1", "B,1,1");
        entity("{ k: k, catalog: amount }", "");
        process("connector.v_again" + id, "amount>50");
        entity("{ k: k, net: amount }", "");
        baseline.runAll();
        assertThat(watch()).isEqualTo("OBSERVING what the Entity reads changed");

        file(connector, "k,catalog,net", "A,100,90", "B,1,95");
        evaluate();

        assertThat(decided()).containsExactlyInAnyOrder("A", "B");
    }

    /** Each part of a definition that moves a value starts the watch again; a column added, or a text for the reader, does not. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        joins:\\n  - { table: LOOK, from: k, to: k, map: { catalog: net } }\\n  | BASELINING
        columns:\\n  amount: { prefer: %s }\\n                             | BASELINING
        columns:\\n  amount: { conflicts: false }\\n                       | BASELINING
        zone: Europe/Paris\\n                                            | BASELINING
        joins:\\n  - { table: MORE, from: k, to: k, map: { net: more } }\\n  | OBSERVING
        zone: UTC\\n                                                     | OBSERVING
        description: Prices of the desk\\n                               | OBSERVING
        columns:\\n  amount: { label: Amount, conflicts: true }\\n        | OBSERVING
        columns:\\n  amount:\\n                                          | OBSERVING
        """)
    void what_moves_a_value_starts_again(String said, String phase) throws Exception {
        file(connector(), "k,catalog,net", "A,100,1");
        String look = "t_again_look_" + id, more = "t_again_more_" + id;
        for (String table : List.of(look, more)) {
            execSql(adminDs, "CREATE TABLE connector." + table + " AS TABLE connector." + stock);
            RegisteredTables.register(adminDs, 1L, table);
        }
        String joined = "joins:\n  - { table: " + look + ", from: k, to: k, map: { net: net } }\n";
        entity("{ k: k, catalog: amount }", joined);
        process("connector.v_again" + id, "amount>50");

        String now = said.replace("\\n", "\n").replace("%s", stock).replace("LOOK", look).replace("MORE", more);
        boolean adds = now.contains(more);
        entity("{ k: k, catalog: amount }", adds ? joined + now.substring("joins:\n".length()) : now.startsWith("joins:") ? now : joined + now);

        assertThat(watch()).startsWith(phase);
    }

    /**
     * The table made again gives its first ids to other rows: X would take the place A left inside, and Y alone decide.
     * Both are the new starting point, and decide nothing; a row that leaves the condition decides, once, when it enters again.
     */
    @Test
    void a_table_deleted_with_its_connector_starts_its_process_again_once_filled() throws Exception {
        UUID connector = connector();
        file(connector, "k,st", "A,KO", "B,OK");
        process("connector." + stock, "st=KO");

        tables.purgeForConnector(connector);
        baseline.runAll();
        assertThat(watch()).isEqualTo("BASELINING its rows were deleted with their connector");
        assertThat(one("SELECT reason FROM core.process_row_watch w JOIN core.process_manifest m ON m.id = w.process_id WHERE m.name = 'again'"))
            .startsWith("the connector that filled its table was deleted");

        execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + connector + "'");
        connector = connector();
        file(connector, "k,st", "X,KO", "Y,KO");
        baseline.runAll();
        evaluate();
        assertThat(watch()).as("claimed, it waits for no other run").isEqualTo("OBSERVING its rows were deleted with their connector, then filled again");
        assertThat(decided()).as("inside when the connector is applied again").isEmpty();

        file(connector, "k,st", "X,OK", "Y,KO");
        evaluate();
        assertThat(decided()).as("X leaves").isEmpty();

        file(connector, "k,st", "X,KO", "Y,KO");
        evaluate();
        assertThat(decided()).as("X enters again, Y never left").containsExactly("X");
        file(connector, "k,st", "X,KO", "Y,KO");
        evaluate();
        assertThat(decided()).as("once").containsExactly("X");
    }

    /**
     * #2945 review: an endpoint writes part of the table, stops, and runs to its end once it is given another table. That it
     * wrote this one says nothing of its end: a starting point taken now would let the rows still to land decide.
     */
    @Test
    void a_run_for_another_table_does_not_start_the_process_again() throws Exception {
        UUID connector = emptiedAndAppliedAgain();
        UUID own = endpointOf(connector);
        ran(connector, own, "Failed", "NULL", stock, true);
        waits("half written");

        target(own, "t_again_other_" + id);
        file(connector, "k,st", "X,KO");
        waits("run to its end, for another table");

        target(own, stock);
        file(connector, "k,st", "X,KO", "Y,KO");
        baseline.runAll();
        evaluate();
        assertThat(watch()).startsWith("OBSERVING");
        assertThat(decided()).as("inside when the table is full").isEmpty();
    }

    /** Nor does a run that ended before the first rows, its source still empty, or one stopped short of its source's end. */
    @Test
    void a_run_that_did_not_fill_the_table_does_not_start_the_process_again() throws Exception {
        UUID connector = emptiedAndAppliedAgain();
        UUID own = endpointOf(connector);
        ran(connector, own, "Completed", "now()", stock, false);
        waits("its source was still empty");
        ran(connector, own, "Partial", "NULL", stock, true);
        waits("half written, whatever ended before");

        ran(connector, own, "Partial", "now()", stock, false);
        baseline.runAll();
        assertThat(watch()).as("read to the end, with something to say").endsWith(", then filled again");   // no real rows here to read
    }

    /** Two endpoints fill the table: the first one done is not enough, and once both are, a later run under way holds nothing. */
    @Test
    void every_endpoint_that_wrote_the_table_has_filled_it() throws Exception {
        UUID connector = emptiedAndAppliedAgain();
        UUID other = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector_endpoint (id, tenant_id, connector_id, name, path, config, enabled) VALUES ('" + other + "', 1, '"
            + connector + "', 'other', '/', '{}'::jsonb, false)");   // its runs are written below, never played
        ran(connector, other, "Failed", "NULL", stock, true);
        file(connector, "k,st", "X,KO");
        waits("the other endpoint has rows still to land");

        ran(connector, other, "Completed", "now()", stock, false);
        ran(connector, other, "Failed", "NULL", stock, true);
        baseline.runAll();
        assertThat(watch()).startsWith("OBSERVING");
    }

    /** A one-shot load has no run: it says itself that its table is full. */
    @Test
    void a_one_shot_loaded_again_starts_its_process_again() {
        String name = "again_" + id;
        UUID connector = oneShot(name, "k,st\nA,KO\n");
        process("ext." + name, "st=KO");
        tables.purgeForConnector(connector);
        execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + connector + "'");
        waits("no rows");

        oneShot(name, "k,st\nX,KO\nY,KO\n");
        baseline.runAll();
        evaluate();
        assertThat(watch()).startsWith("OBSERVING");
        assertThat(decided()).isEmpty();
    }

    /**
     * The delete comes as the load lets its connector go for the last time, its rows counted: the table is gone, and the
     * load that ends after it does not say it is full.
     */
    @Test
    void a_one_shot_deleted_as_its_load_ends_leaves_its_process_waiting() {
        String name = "again_" + id;
        String connector = oneShot(name, "k,st\nA,KO\n").toString();
        process("ext." + name, "st=KO");
        AtomicInteger holds = new AtomicInteger();
        AtomicInteger deleted = new AtomicInteger();
        doAnswer(hold -> {
            if (holds.incrementAndGet() == 3) {   // the table made ready, the one batch, then the count
                transactions.registerInterposedSynchronization(new Synchronization() {
                    @Override
                    public void beforeCompletion() { }

                    @Override
                    public void afterCompletion(int status) {
                        deleted.set(given().headers(TestIdentity.tenantAndUser(1)).delete("/api/platform/connectors/" + connector).statusCode());
                    }
                });
            }
            return hold.callRealMethod();
        }).when(connectors).findByIdForTenantForShare(any(), any());

        load(name, "k,st\nB,KO\n").then().statusCode(409);

        assertThat(holds).hasValue(3);
        assertThat(deleted).hasValue(204);
        waits("deleted after its last row");
    }

    private static UUID oneShot(String name, String csv) {
        return UUID.fromString(load(name, csv).then().log().ifValidationFails().statusCode(200).extract().path("connectorId"));
    }

    private static Response load(String name, String csv) {
        return given().headers(TestIdentity.tenantAndUser(1)).multiPart("name", name).multiPart("scope", "again")
            .multiPart("file", name + ".csv", csv.getBytes(StandardCharsets.UTF_8), "text/csv")
            .post("/api/platform/sources/csv/ingest");
    }

    /** A process on the stock, whose connector was deleted, then applied again and not run yet. */
    private UUID emptiedAndAppliedAgain() throws Exception {
        UUID connector = connector();
        file(connector, "k,st", "A,KO");
        process("connector." + stock, "st=KO");
        tables.purgeForConnector(connector);
        execSql(adminDs, "DELETE FROM connector.connector WHERE id = '" + connector + "'");
        return connector();
    }

    private UUID endpointOf(UUID connector) {
        return UUID.fromString(one("SELECT id::text FROM connector.connector_endpoint WHERE connector_id = '" + connector + "'"));
    }

    private void waits(String why) {
        baseline.runAll();
        assertThat(watch()).as(why).isEqualTo("BASELINING its rows were deleted with their connector");
    }

    private void target(UUID endpoint, String table) {
        execSql(adminDs, "UPDATE connector.connector_endpoint SET config = jsonb_set(config, '{name}', '\"" + table.substring(2)
            + "\"') WHERE id = '" + endpoint + "'");
    }

    /** A run that ended now, for {@code table}; {@code wrote}: with rows of its own in it. */
    private void ran(UUID connector, UUID endpoint, String status, String coverage, String table, boolean wrote) {
        UUID run = UUID.randomUUID();
        execSql(adminDs, "INSERT INTO connector.connector_run (id, tenant_id, connector_id, endpoint_id, status, sync_mode, triggered_by, "
            + "started_at, ended_at, source_coverage_at, process_readers) VALUES ('" + run + "', 1, '" + connector + "', '" + endpoint + "', '"
            + status + "', 'Incremental', 'manual', clock_timestamp(), clock_timestamp(), " + coverage + ", ARRAY['connector." + table + "'])");
        if (!wrote) return;
        execSql(adminDs, "INSERT INTO connector.run_table_mutation (tenant_id, run_id, table_schema, table_name, rows_written) "
            + "VALUES (1, '" + run + "', 'connector', '" + table + "', 1)");
        execSql(adminDs, "INSERT INTO connector.endpoint_table (tenant_id, endpoint_id, table_schema, table_name) VALUES (1, '" + endpoint
            + "', 'connector', '" + table + "') ON CONFLICT DO NOTHING");
    }

    private void file(UUID connector, String header, String... rows) throws Exception {
        Path file = dir.resolve("stock.csv");
        Files.writeString(file, header + "\n" + String.join("\n", rows) + "\n");
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(++stamp)));
        assertThat(engine.runSync(connector, new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Completed.class);
    }

    private void entity(String map, String more) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body("kind: Entity\nname: Again" + id + "\nmatch: [k]\nscopes: [again]\nsources:\n  - table: " + stock + "\n    map: " + map
                + "\n" + more).post("/api/entities/apply").then().log().ifValidationFails().statusCode(200);
    }

    private void process(String on, String when) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: again }
            spec:
              scope: again
              on: { event: data.row.changed, table: %s }
              when: [ "%s" ]
              emit: { type: decision.again, message: "decided", key: k }
            """.formatted(on, when);
        execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, 'again', '"
            + yaml.replace("'", "''") + "', 'again', '" + on + "', 'decision.again')");
        RowWatchFixture.baselining(adminDs, 1, "again");
        baseline.runAll();   // the starting point: what is inside already
        assertThat(watch()).startsWith("OBSERVING");
    }

    private void evaluate() {
        sweptByHand(adminDs, "process", consumer::tick);
    }

    private String watch() {
        return one("SELECT w.phase || ' ' || w.baseline_cause FROM core.process_row_watch w "
            + "JOIN core.process_manifest m ON m.id = w.process_id WHERE m.name = 'again'");
    }

    private String one(String sql) {
        return Jdbc.query(adminDs, "WatchStartsAgainIT.one", sql, ps -> { }, rs -> rs.getString(1)).getFirst();
    }

    private List<String> decided() {
        return Jdbc.query(adminDs, "WatchStartsAgainIT.decided", "SELECT payload ->> 'entity_key' FROM core.event_outbox "
            + "WHERE event_type = 'decision.again' ORDER BY id", ps -> { }, rs -> rs.getString(1).replaceFirst(".*:", ""));
    }

    private UUID connector() {
        String path = dir.resolve("stock.csv").toString();
        return TenantContext.callAsSystem(() -> QuarkusTransaction.requiringNew().call(() -> {
            Connector c = new Connector();
            c.setTenantId(1L);
            c.setName("again-" + id);
            c.setTypeId("csv-file");
            c.setTags(List.of("again"));
            c.setConfig(Map.of("kind", "csv-file", "transport", Map.of("kind", "local", "path", path), "parser", Map.of("has_header", true),
                "refresh", Map.of("max_removed", "off")));
            connectors.persistAndFlush(c);
            ConnectorEndpoint ep = new ConnectorEndpoint();
            ep.setConnectorId(c.getId());
            ep.setTenantId(1L);
            ep.setName("default");
            ep.setMethod("GET");
            ep.setPath(path);
            ep.setEnabled(true);
            ep.setConfig(Map.of("name", stock.substring(2)));
            endpoints.persist(ep);
            return c.getId();
        }));
    }
}

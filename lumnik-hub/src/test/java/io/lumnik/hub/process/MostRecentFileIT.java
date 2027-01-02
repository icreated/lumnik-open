package io.lumnik.hub.process;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.FolderRun;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.testsupport.TenantReads;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2856: of a folder of files, the whole row of the most recent file is a key's current one, by the file's modification
 * date, then its path. The order the files are read in, and what a run reads, change nothing.
 */
@QuarkusTest
class MostRecentFileIT {

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject ProcessConsumer consumer;
    @Inject FolderRun folders;
    @Inject LookupFanOut fanOut;
    @Inject MatchIndexes matchIndexes;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @TempDir Path dir;

    private final String id = Long.toString(System.nanoTime(), 36);
    private final String table = "recent_" + id;
    private UUID connector;

    @BeforeEach
    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name LIKE 'recent-%'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = 'decision.recent'");
    }

    @Test
    void the_order_of_reading_does_not_choose() throws Exception {
        file("a", 20, "A,Z-NEW");
        file("b", 10, "A,OLD", "B,ONLY");
        run();
        entity();

        assertThat(current("A")).as("a.csv is read first, and is the most recent").isEqualTo("Z-NEW");
        assertThat(current("B")).isEqualTo("ONLY");
    }

    @Test
    void two_files_of_one_instant_are_told_apart_by_their_path() throws Exception {
        file("a", 10, "A,A-FILE");
        file("b", 10, "A,B-FILE");
        run();
        entity();

        assertThat(current("A")).isEqualTo("B-FILE");
    }

    /** One file is read to its end before the other: no value of one row beside another's. */
    @Test
    void the_whole_row_wins_an_empty_cell_included() throws Exception {
        file("a", 10, "A,OLD");
        file("b", 20, "A,");
        run();
        entity();

        assertThat(current("A")).isNull();
    }

    @Test
    void two_rows_of_one_key_in_the_most_recent_file_still_disagree() throws Exception {
        file("a", 20, "A,X", "A,Y");
        file("b", 10, "A,Z");
        run();
        entity();

        assertThat(one("SELECT _conflicts ->> 'st' FROM connector.v_recent" + id + " WHERE k = 'A'"))
            .contains("X", "Y").doesNotContain("Z");
    }

    @Test
    void a_late_older_file_changes_nothing_and_decides_nothing() throws Exception {
        file("b", 20, "A,OK", "B,OK");
        run();
        entity();
        process();
        file("c", 5, "A,KO");
        run();
        evaluate();

        assertThat(current("A")).isEqualTo("OK");
        assertThat(decided()).isEmpty();
    }

    /** KO, OK, then KO again: the last file writes no new row, and still changes what is read. */
    @Test
    void a_value_that_comes_back_is_current_again_and_decides() throws Exception {
        file("a", 10, "A,KO", "B,OK");
        run();
        entity();
        process();
        file("b", 20, "A,OK", "B,OK");
        run();
        evaluate();
        assertThat(decided()).isEmpty();
        assertThat(current("A")).isEqualTo("OK");

        file("c", 30, "A,KO", "B,OK");
        run();
        evaluate();

        assertThat(current("A")).isEqualTo("KO");
        assertThat(decided()).containsExactly("A");
    }

    @Test
    void an_export_that_repeats_its_rows_is_silent() throws Exception {
        file("a", 10, "A,OK", "B,OK");
        run();
        entity();
        process();
        long told = told();
        file("b", 20, "A,OK", "B,OK");
        run();

        assertThat(told()).isEqualTo(told);
        assertThat(one("SELECT count(DISTINCT _file) || ' ' || min(_file) FROM connector.t_" + table)).startsWith("1 ").endsWith("b.csv");
        assertThat(one("SELECT count(*) FROM connector.t_" + table)).isEqualTo("2");
        assertThat(written()).as("the metrics have nothing to build again").isEqualTo("2");
    }

    /** The two rows of A land in two batches: half moved, the key looks changed, and is not. */
    @Test
    void a_repeated_export_is_silent_whatever_its_size_and_its_disputes() throws Exception {
        String[] rows = new String[1201];
        for (int i = 0; i < 1200; i++) rows[i] = "K" + i + ",OK";
        rows[0] = "A,X";
        rows[1200] = "A,Y";
        file("a", 10, rows);
        run();
        entity();
        process();
        long told = told();
        file("b", 20, rows);
        run();

        assertThat(told()).isEqualTo(told);
        assertThat(written()).isEqualTo("1201");
    }

    /** A run that failed after a file moved rows: the next run tells what both changed, and what neither did it does not. */
    @Test
    void what_a_stopped_run_moved_is_judged_by_the_next() throws Exception {
        file("a", 10, "A,KO", "B,OK");
        run();
        entity();
        process();
        file("b", 20, "A,OK", "B,OK");
        run();
        evaluate();
        file("c", 30, "A,KO", "B,OK");
        Files.writeString(dir.resolve("d.csv"), "k,_file\nA,x\n");   // a header the hub refuses: the run fails there
        assertThat(engine.runSync(connector, new RunTrigger.Manual(1L))).isNotInstanceOf(RunStatus.Completed.class);
        evaluate();
        assertThat(decided()).isEmpty();

        Files.delete(dir.resolve("d.csv"));
        run();
        evaluate();

        assertThat(decided()).containsExactly("A");
    }

    /** New in a run that failed, replaced by it, and back with the next: told as new, it was read as replaced since. */
    @Test
    void a_value_that_came_and_went_and_came_back_between_two_judgements_decides() throws Exception {
        file("a", 10, "A,OK", "B,OK");
        run();
        entity();
        process();
        file("b", 20, "A,KO", "B,OK");
        file("c", 30, "A,OK", "B,OK");
        Files.writeString(dir.resolve("d.csv"), "k,_file\nA,x\n");
        assertThat(engine.runSync(connector, new RunTrigger.Manual(1L))).isNotInstanceOf(RunStatus.Completed.class);
        evaluate();
        assertThat(decided()).as("OK by the time it is read").isEmpty();

        file("d", 40, "A,KO", "B,OK");
        run();
        evaluate();

        assertThat(decided()).containsExactly("A");
    }

    /** A run that ends Partial (a guessed encoding, say) judged its folder all the same: the next starts from there. */
    @Test
    void a_run_that_judged_is_not_judged_again_whatever_its_status() throws Exception {
        file("a", 10, "A,KO", "B,OK");
        run();
        entity();
        process();
        for (int day = 2; day < 6; day++) {
            file("f" + day, day * 10, day % 2 == 0 ? "A,OK" : "A,KO", "B,OK");
            run();
            execSql(adminDs, "UPDATE connector.connector_run SET status = 'Partial' WHERE connector_id = '" + connector + "'");
            evaluate();
        }

        assertThat(decided()).as("KO again on days 3 and 5").containsExactly("A", "A");
    }

    /** A lookup compares its key as the view does: 7 and 7.0 are one, and the row that comes back changes what it shows. */
    @Test
    void a_lookup_value_that_comes_back_under_another_writing_of_its_key_decides() throws Exception {
        Path orders = Files.createDirectory(dir.resolve("orders")).resolve("orders.csv");
        Files.writeString(orders, "k,code\nO-1,7\n");
        run(connector("recent_orders_" + id, orders));
        execSql(adminDs, "ALTER TABLE connector.t_recent_orders_" + id + " ALTER COLUMN code TYPE numeric USING code::numeric");
        file("a", 10, "7,KO");
        run();
        apply("kind: Entity\nname: Recent" + id + "\nmatch: [k]\nscopes: [recent]\nsources:\n  - table: t_recent_orders_" + id
            + "\n    map: { k: k, code: code }\njoins:\n  - { table: t_" + table + ", from: code, to: k, map: { st: st } }\n");
        process();
        matchIndexes.ensureReverse(matchIndexes.reverse(matchIndexes.storedEntityHubwide("connector.v_recent" + id).orElseThrow()));
        file("b", 20, "7.0,OK");
        run();
        evaluate();
        assertThat(current("O-1")).isEqualTo("OK");

        file("c", 30, "7,KO");
        run();
        evaluate();

        assertThat(current("O-1")).isEqualTo("KO");
        assertThat(decided()).containsExactly("O-1");
    }

    /** An Entity whose stored definition no longer reads keeps its view, and no connector from its table. */
    @Test
    void an_entity_that_no_longer_compiles_does_not_stop_the_folder() throws Exception {
        file("a", 10, "A,OLD");
        run();
        withoutItsFileColumns();
        entity();
        execSql(adminDs, "UPDATE connector.entity_manifest SET yaml_text = 'kind: Nothing' WHERE name = 'recent" + id + "'");
        try {
            file("b", 30, "A,NEW");
            run();
            assertThat(one("SELECT count(*) FROM connector.t_" + table + " WHERE _file IS NOT NULL")).isEqualTo("1");
        } finally {
            execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = 'recent" + id + "'");
        }
    }

    /** A log that grew while it was read: its rows take the date it has at its end, all of them. */
    @Test
    void the_rows_of_a_file_written_meanwhile_take_its_last_date() throws Exception {
        file("a", 10, "A,X");
        run();
        UUID run = UUID.fromString(one("SELECT _file_run::text FROM connector.t_" + table));
        Instant last = Instant.parse("2026-01-01T00:01:00Z");
        folders.end(new MappingTarget.Table("connector", "t_" + table, true, MappingTarget.OnConflict.SKIP, List.of()), 1L, connector, run,
            run, Map.of(one("SELECT _file FROM connector.t_" + table), last));

        assertThat(one("SELECT (_file_at = '" + last + "')::text FROM connector.t_" + table)).isEqualTo("true");
    }

    /** A table from before the columns: its rows have no file, any file is more recent, and the view follows by itself. */
    @Test
    void a_table_made_before_gets_the_columns_and_its_view_reads_them() throws Exception {
        file("a", 10, "A,OLD", "B,OLD");
        run();
        withoutItsFileColumns();
        entity();
        file("b", 30, "A,NEW");
        run();
        file("c", 20, "A,LATE");
        run();

        assertThat(current("A")).isEqualTo("NEW");
        assertThat(current("B")).as("no file says otherwise").isEqualTo("OLD");
    }

    @Test
    void a_source_column_of_the_hubs_own_name_is_refused_by_name() throws Exception {
        Files.writeString(dir.resolve("a.csv"), "k,_file\nA,x\n");
        connector = connector(table, dir.resolve("*.csv"));
        assertThat(engine.runSync(connector, new RunTrigger.Manual(1L))).isNotInstanceOf(RunStatus.Completed.class);

        assertThat(one("SELECT error_message FROM connector.connector_run WHERE connector_id = '" + connector + "'"))
            .contains("source column '_file'").contains("map-columns");
    }

    /** The table is shared: a source of another kind that took the name would keep every folder out of it. */
    @Test
    void a_table_whose_file_column_is_a_sources_is_refused_in_words() throws Exception {
        file("a", 10, "A,OK");
        run();
        execSql(adminDs, "ALTER TABLE connector.t_" + table + " DROP COLUMN _file_at, ALTER COLUMN _file TYPE bigint USING NULL");
        file("b", 20, "A,KO");
        assertThat(engine.runSync(connector, new RunTrigger.Manual(1L))).isNotInstanceOf(RunStatus.Completed.class);

        assertThat(one("SELECT string_agg(error_message, '') FROM connector.connector_run WHERE connector_id = '" + connector + "'"))
            .contains("connector.t_" + table + " has a column _file or _file_at or _file_before or _file_run that a source filled");
    }

    /**
     * #2943 review: a source's own columns, of these names and these very types, in a table made before the names were kept.
     * The entity reads them as any other, and its current row stays the last run's; a folder is refused beside them, in words.
     */
    @Test
    void a_sources_own_columns_of_these_names_are_not_the_folders() throws Exception {
        file("a", 10, "A,OLD");
        run();
        withoutItsFileColumns();
        execSql(adminDs, "ALTER TABLE connector.t_" + table + " ADD COLUMN _file_at timestamptz, ADD COLUMN _file text");
        execSql(adminDs, "UPDATE connector.t_" + table + " SET _file_at = '2030-01-01Z', _file = 'z.pdf'");
        execSql(adminDs, "INSERT INTO connector.t_" + table + " (tenant_id, _row_hash, _run_id, _source, _mapping_version, k, st, _file_at, _file) "
            + "SELECT tenant_id, 'newer', gen_random_uuid(), _source, _mapping_version, 'A', 'NEW', '2020-01-01Z', 'a.pdf' FROM connector.t_" + table);
        entity();
        assertThat(one("SELECT st FROM connector.v_recent" + id)).as("the last row, whatever dates the source holds").isEqualTo("NEW");

        file("b", 20, "A,FOLDER");
        assertThat(engine.runSync(connector, new RunTrigger.Manual(1L))).isNotInstanceOf(RunStatus.Completed.class);
        assertThat(one("SELECT string_agg(error_message, '') FROM connector.connector_run WHERE connector_id = '" + connector + "'"))
            .contains("connector.t_" + table + " has a column _file or _file_at or _file_before or _file_run that a source filled");
        assertThat(one("SELECT string_agg(_file, ',' ORDER BY _file) FROM connector.t_" + table)).as("untouched").isEqualTo("a.pdf,z.pdf");
    }

    /** The identity's row is the most recent file's, and it is that one the other source is matched with. */
    @Test
    void an_identity_is_resolved_from_its_most_recent_row() throws Exception {
        file("a", 20, "A,new@x.test");
        file("b", 10, "A,old@x.test");
        run();
        Path crm = Files.createDirectory(dir.resolve("crm")).resolve("crm.csv");
        Files.writeString(crm, "k,st\nC,new@x.test\n");
        run(connector("recent_crm_" + id, crm));
        apply("kind: Entity\nname: Recent" + id + "\nscopes: [recent]\nsources:\n"
            + "  - table: t_" + table + "\n    map: { k: code, st: mail }\n"
            + "  - table: t_recent_crm_" + id + "\n    map: { k: code, st: mail }\n"
            + "resolution:\n  identity:\n    t_" + table + ": code\n    t_recent_crm_" + id + ": code\n"
            + "  cascade:\n    - id: by-mail\n      exact: { fields: [mail] }\n");
        given().headers(TestIdentity.tenantAndUser(1)).post("/api/entities/Recent" + id + "/resolve").then().statusCode(200);

        assertThat(one("SELECT count(DISTINCT entity_id) FROM core.entity_identity WHERE entity_type = 'recent" + id + "'"))
            .isEqualTo("1");

        // a run that reads an older file only: the identity stays on its most recent row
        file("c", 5, "A,older@x.test");
        run();
        assertThat(one("SELECT count(DISTINCT entity_id) || ' ' || string_agg(DISTINCT state, ',') FROM core.entity_identity "
            + "WHERE entity_type = 'recent" + id + "'")).isEqualTo("1 resolved");
    }

    // ---- the folder

    private void withoutItsFileColumns() {
        execSql(adminDs, "ALTER TABLE connector.t_" + table + " DROP COLUMN IF EXISTS _file_at, DROP COLUMN IF EXISTS _file, "
            + "DROP COLUMN IF EXISTS _file_run, DROP COLUMN IF EXISTS _file_before");
    }

    /** What the runs told the metrics they changed. */
    private String written() {
        return one("SELECT sum(rows_written) FROM connector.run_table_mutation WHERE table_name = 't_" + table + "'");
    }

    private void file(String name, int at, String... rows) throws Exception {
        Path file = dir.resolve(name + ".csv");
        Files.writeString(file, "k,st\n" + String.join("\n", rows) + "\n");
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(at)));
    }

    private void run() {
        if (connector == null) connector = connector(table, dir.resolve("*.csv"));
        run(connector);
    }

    private void run(UUID connector) {
        assertThat(engine.runSync(connector, new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Completed.class);
    }

    private UUID connector(String table, Path files) {
        return TenantContext.callAsSystem(() -> QuarkusTransaction.requiringNew().call(() -> {
            String path = files.toString();
            Connector c = new Connector();
            c.setTenantId(1L);
            c.setName(table.replace('_', '-'));
            c.setTypeId("csv-file");
            c.setTags(List.of("recent"));
            c.setConfig(Map.of("kind", "csv-file", "transport", Map.of("kind", "local", "path", path), "parser", Map.of("has_header", true)));
            connectors.persistAndFlush(c);
            ConnectorEndpoint ep = new ConnectorEndpoint();
            ep.setConnectorId(c.getId());
            ep.setTenantId(1L);
            ep.setName("default");
            ep.setMethod("GET");
            ep.setPath(path);
            ep.setEnabled(true);
            ep.setConfig(Map.of("name", table));
            endpoints.persist(ep);
            return c.getId();
        }));
    }

    // ---- what reads it

    private void entity() {
        apply("kind: Entity\nname: Recent" + id + "\nmatch: [k]\nscopes: [recent]\nsources:\n  - table: t_" + table
            + "\n    map: { k: k, st: st }\n");
    }

    private void apply(String yaml) {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(yaml).post("/api/entities/apply").then().log().ifValidationFails().statusCode(200);
    }

    private void process() {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: recent-p }
            spec:
              scope: recent
              on: { event: data.row.changed, table: connector.v_recent%s }
              when: [ "st=KO" ]
              emit: { type: decision.recent, message: "decided" }
            """.formatted(id);
        execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, "
            + "'recent-p', '" + yaml.replace("'", "''") + "', 'recent', 'connector.v_recent" + id + "', 'decision.recent')");
        RowWatchFixture.observing(adminDs, 1, "recent-p");
    }

    private void evaluate() {
        sweptByHand(adminDs, "process", consumer::tick);
        fanOut.drain(500);   // a lookup's row reaches the rows that read it
    }

    private List<String> decided() {
        return Jdbc.query(adminDs, "MostRecentFileIT.decided", "SELECT payload ->> 'entity_key' FROM core.event_outbox "
            + "WHERE event_type = 'decision.recent' ORDER BY id", ps -> { }, rs -> rs.getString(1).replaceFirst(".*:", ""));
    }

    private long told() {
        return scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE event_type = '" + RowEventGate.DATA_ROW_CHANGED
            + "' AND entity LIKE '%" + table + "'");
    }

    private String current(String key) {
        return one("SELECT st FROM connector.v_recent" + id + " WHERE k = '" + key + "'");
    }

    private String one(String sql) {
        return TenantReads.query(adminDs, 1, "MostRecentFileIT.one", sql, ps -> { }, rs -> rs.getString(1)).getFirst();
    }
}

package io.lumnik.hub.process;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.PromotedColumn;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.SqlType;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbWriter;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.runtime.ConnectorEngine;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.EventPatterns;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.testsupport.RowWatchFixture;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static io.lumnik.hub.testsupport.EventItSupport.sweptByHand;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2837: a row a file no longer holds leaves its table, and what is left can put the fused row inside a Process's
 * condition: another source's value now shows, an older reading is the current one, a lookup key is no longer held twice.
 * Nothing was written that a Process listens to, and no decision was born.
 */
@QuarkusTest
class RowLeftSourceIT {

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject ProcessConsumer consumer;
    @Inject LookupFanOut fanOut;
    @Inject HybridJsonbWriter hybrid;
    @Inject MatchIndexes matchIndexes;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @TempDir Path dir;

    private final String id = Long.toString(System.nanoTime(), 36);
    private final Map<String, UUID> runs = new HashMap<>();
    private int stamp;

    @BeforeEach
    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name LIKE 'left-%'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type LIKE 'decision.left%'");
    }

    /** The ERP said OK and the CRM says KO; the ERP's row leaves its file. */
    @Test
    void the_value_another_source_holds_shows_and_decides() throws Exception {
        file("erp", "k,st", "A,OK", "B,OK", "C,OK");
        file("crm", "k,st", "A,KO", "B,KO");
        entity("Two", "match: [k]", source("erp", "{ k: k, st: st }"), source("crm", "{ k: k, st: st }"));
        process("two", "st=KO");

        file("erp", "k,st", "B,OK", "C,OK");
        evaluate();

        assertThat(decided()).containsExactly("A");
        file("erp", "k,st", "B,OK");   // C is held by no source now: nothing to decide
        evaluate();
        assertThat(decided()).containsExactly("A");
    }

    /** Its newest reading withdrawn, a room reads the one before; the older rows of the file are unchanged. */
    @Test
    void the_reading_before_becomes_the_current_one_and_decides() throws Exception {
        file("co2", "seq,room,ppm", "1,R-1,950", "2,R-1,600", "2,R-2,500");
        entity("Room", "match: [room]", source("co2", "{ room: room, ppm: ppm, seq: seq }") + "\n    latest_by: seq");
        process("room", "ppm=950");

        file("co2", "seq,room,ppm", "1,R-1,950", "2,R-2,500");
        evaluate();

        assertThat(decided()).containsExactly("R-1");
    }

    /** A key a lookup holds twice leaves the joined column empty; one of the two leaves, and the other is read. */
    @Test
    void a_lookup_key_no_longer_held_twice_is_read_and_decides() throws Exception {
        file("lots", "lot,asset", "L-1,A-1", "L-2,A-2");
        file("assets", "asset,state", "A-1,DOWN", "A-1,UP", "A-2,UP");
        entity("Lot", "match: [lot]", source("lots", "{ lot: lot, asset: asset }"))
            .append("joins:\n  - { table: " + table("assets") + ", from: asset, to: asset, map: { state: state } }\n");
        apply();
        process("lot", "state=DOWN");
        matchIndexes.ensureReverse(matchIndexes.reverse(matchIndexes.storedEntityHubwide("connector.v_lot" + id).orElseThrow()));

        file("assets", "asset,state", "A-1,DOWN", "A-2,UP");
        evaluate();

        assertThat(decided()).containsExactly("L-1");
    }

    /** What a refresh writes for it is the hub's own: a subscriber to the rows' changes sees none. */
    @Test
    void only_the_processes_hear_of_it() throws Exception {
        file("erp", "k,st", "A,OK", "B,OK", "C,OK");
        file("crm", "k,st", "A,KO");
        entity("Heard", "match: [k]", source("erp", "{ k: k, st: st }"), source("crm", "{ k: k, st: st }"));
        process("heard", "st=KO");
        long changed = events(RowEventGate.DATA_ROW_CHANGED);

        // A leaves; B's value changes: its new version's own event says it
        file("erp", "k,st", "B,DONE", "C,OK");

        assertThat(events(RowEventGate.DATA_ROW_CHANGED) - changed).isEqualTo(1);
        assertThat(events(RowEventGate.ROW_LEFT)).isEqualTo(1);
        for (String pattern : List.of("data.*", "data.row.changed", "hub.*", RowEventGate.ROW_LEFT)) {
            assertThat(EventPatterns.matches(pattern, RowEventGate.ROW_LEFT)).as(pattern).isFalse();
        }
    }

    /** A row keeps its own key and takes another customer's: the customer it leaves reads what the CRM says. */
    @Test
    void a_row_of_a_keyed_table_that_takes_another_key_decides_for_the_one_it_leaves() throws Exception {
        String orders = "left_orders_" + id;
        execSql(adminDs, "CREATE TABLE public." + orders + " (no bigint PRIMARY KEY, k text, st text)");
        execSql(adminDs, "INSERT INTO public." + orders + " VALUES (1, 'A', 'OK'), (2, 'B', 'OK')");
        execSql(adminDs, "GRANT SELECT ON public." + orders + " TO lumnik_app");
        UUID connector = connector("orders", "jdbc-generic", "/" + orders, Map.of(
            "url", adminDs.getConfiguration().connectionPoolConfiguration().connectionFactoryConfiguration().jdbcUrl(),
            "user", "lumnik_app", "password", "lumnik_app_dev_password", "dialect", "postgres", "schema", "public",
            "name", orders, "mode", "full", "pk_columns", List.of("no")));
        run(connector);
        file("crm", "k,st", "A,KO", "B,KO");
        entity("Moved", "match: [k]", source("orders", "{ k: k, st: st }"), source("crm", "{ k: k, st: st }"));
        process("moved", "st=KO");

        execSql(adminDs, "UPDATE public." + orders + " SET k = 'Z' WHERE no = 1");
        execSql(adminDs, "DELETE FROM connector.connector_cursor WHERE connector_id = '" + connector + "'");
        run(connector);
        evaluate();

        assertThat(decided()).containsExactly("A");
        assertThat(events(RowEventGate.ROW_LEFT)).as("the other rows kept their key").isEqualTo(1);
    }

    /** The same of a REST endpoint's table, whose event names its row by an id: the row that left has none to give. */
    @Test
    void a_row_of_a_rest_table_that_takes_another_key_decides_for_the_one_it_leaves() throws Exception {
        HybridJsonbSpec orders = new HybridJsonbSpec("connector.left_rest_" + id, "$.no", List.of(
            new PromotedColumn("k", "$.k", SqlType.TEXT, Optional.empty()), new PromotedColumn("st", "$.st", SqlType.TEXT, Optional.empty())));
        UUID connector = connector("rest", "rest-generic", "/orders", Map.of("base_url", "https://erp.test"));
        UUID endpoint = Jdbc.queryOne(adminDs, "endpoint", "SELECT id FROM connector.connector_endpoint WHERE connector_id = ?",
            ps -> ps.setObject(1, connector), rs -> rs.getObject(1, UUID.class)).orElseThrow();
        rest(orders, connector, endpoint, Map.of("no", 1, "k", "A", "st", "OK"), Map.of("no", 2, "k", "B", "st", "OK"));
        file("crm", "k,st", "A,KO", "B,KO");
        entity("Rest", "match: [k]", "  - table: left_rest_" + id + "\n    map: { k: k, st: st }", source("crm", "{ k: k, st: st }"));
        process("rest", "st=KO");

        rest(orders, connector, endpoint, Map.of("no", 1, "k", "Z", "st", "OK"), Map.of("no", 2, "k", "B", "st", "OK"));
        evaluate();

        assertThat(decided()).containsExactly("A");
    }

    /** The endpoint no longer fills one of the key's two columns: its rows still hold it, and leave the whole key. */
    @Test
    void a_row_of_a_rest_table_leaves_the_key_its_columns_hold_whatever_the_endpoint_fills_now() throws Exception {
        PromotedColumn k = new PromotedColumn("k", "$.k", SqlType.TEXT, Optional.empty());
        PromotedColumn dom = new PromotedColumn("dom", "$.dom", SqlType.TEXT, Optional.empty());
        PromotedColumn st = new PromotedColumn("st", "$.st", SqlType.TEXT, Optional.empty());
        String target = "connector.left_pair_" + id;
        UUID connector = connector("pair", "rest-generic", "/orders", Map.of("base_url", "https://erp.test"));
        UUID endpoint = Jdbc.queryOne(adminDs, "endpoint", "SELECT id FROM connector.connector_endpoint WHERE connector_id = ?",
            ps -> ps.setObject(1, connector), rs -> rs.getObject(1, UUID.class)).orElseThrow();
        rest(new HybridJsonbSpec(target, "$.no", List.of(k, dom, st)), connector, endpoint,
            Map.of("no", 1, "k", "A", "dom", "X", "st", "OK"), Map.of("no", 2, "k", "B", "dom", "Y", "st", "OK"));
        file("crm", "k,dom,st", "A,X,KO", "B,Y,KO");
        entity("Pair", "match: [k, dom]", "  - table: left_pair_" + id + "\n    map: { k: k, dom: dom, st: st }",
            source("crm", "{ k: k, dom: dom, st: st }"));
        process("pair", "st=KO");

        rest(new HybridJsonbSpec(target, "$.no", List.of(k, st)), connector, endpoint,
            Map.of("no", 1, "k", "Z", "st", "OK"), Map.of("no", 2, "k", "B", "st", "OK"));
        evaluate();

        assertThat(Jdbc.query(adminDs, "decided", "SELECT payload ->> 'entity_key' FROM core.event_outbox WHERE event_type = 'decision.left'",
            ps -> { }, rs -> rs.getString(1))).singleElement().asString().contains("A").endsWith("X");
    }

    /** Two Entities watch 26 columns each of one table: PostgreSQL passes a function 100 arguments, so 50 columns, at most. */
    @ParameterizedTest
    @ValueSource(strings = {"csv", "rest"})
    void a_table_watched_through_more_than_fifty_columns_is_still_written(String writer) throws Exception {
        List<String> columns = IntStream.rangeClosed(1, 52).mapToObj(i -> "c" + i).toList();
        String table = "left_wide_" + writer + "_" + id;
        List<PromotedColumn> promoted = Stream.concat(columns.stream(), Stream.of("st"))
            .map(c -> new PromotedColumn(c, "$." + c, SqlType.TEXT, Optional.empty())).toList();
        HybridJsonbSpec spec = new HybridJsonbSpec("connector." + table, "$.no", promoted);
        UUID connector = connector("wide", "rest-generic", "/orders", Map.of("base_url", "https://erp.test"));
        UUID endpoint = Jdbc.queryOne(adminDs, "endpoint", "SELECT id FROM connector.connector_endpoint WHERE connector_id = ?",
            ps -> ps.setObject(1, connector), rs -> rs.getObject(1, UUID.class)).orElseThrow();
        boolean csv = writer.equals("csv");
        String header = String.join(",", columns) + ",st";
        if (csv) file("wide_csv", header, line(columns, "A"), line(columns, "B"));
        else rest(spec, connector, endpoint, item(1, columns, "A"), item(2, columns, "B"));
        for (List<String> half : List.of(columns.subList(0, 26), columns.subList(26, 52))) {
            String name = "W" + half.getFirst();
            entity(name, "match: [" + String.join(", ", half) + "]", "  - table: " + (csv ? table("wide_csv") : table) + "\n    map: { "
                + half.stream().map(c -> c + ": " + c).collect(Collectors.joining(", ")) + ", st: st }");
            process(name.toLowerCase(Locale.ROOT), "st=KO");
        }

        if (csv) file("wide_csv", header, line(columns, "B"));
        else rest(spec, connector, endpoint, item(1, columns, "Z"), item(2, columns, "B"));

        assertThat(events(RowEventGate.ROW_LEFT)).isEqualTo(1);
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.event_outbox, jsonb_each_text(carried) k WHERE event_type = '"
            + RowEventGate.ROW_LEFT + "' AND entity LIKE '%" + id + "' AND k.value = 'A'")).isEqualTo(52);
    }

    private static String line(List<String> columns, String value) {
        return columns.stream().map(c -> value).collect(Collectors.joining(",")) + ",OK";
    }

    private static Map<String, Object> item(int no, List<String> columns, String value) {
        Map<String, Object> item = new HashMap<>(Map.of("no", no, "st", "OK"));
        columns.forEach(c -> item.put(c, value));
        return item;
    }

    /** A dead letter outlives its outbox row: replayed, it still knows the key. */
    @Test
    void a_letter_replayed_once_its_event_is_purged_still_decides() throws Exception {
        file("erp", "k,st", "A,OK", "B,OK");
        file("crm", "k,st", "A,KO");
        entity("Letter", "match: [k]", source("erp", "{ k: k, st: st }"), source("crm", "{ k: k, st: st }"));
        process("letter", "st=KO");
        file("erp", "k,st", "B,OK");
        String envelope = Jdbc.queryOne(adminDs, "envelope", "SELECT to_jsonb(o)::text FROM core.event_outbox o WHERE event_type = ? "
            + "AND entity LIKE ?", ps -> {
                ps.setString(1, RowEventGate.ROW_LEFT);
                ps.setString(2, "%" + id);
            }, rs -> rs.getString(1)).orElseThrow();
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = '" + RowEventGate.ROW_LEFT + "' AND entity LIKE '%" + id + "'");

        TenantContext.runAsSystem(() -> consumer.replay(EventOutboxRow.restored(envelope), ""));

        assertThat(decided()).containsExactly("A");
    }

    @SafeVarargs
    private void rest(HybridJsonbSpec spec, UUID connector, UUID endpoint, Map<String, Object>... items) {
        List<Map<String, Object>> sys = Stream.of(items).<Map<String, Object>>map(i -> Map.of("_row_hash", "h" + i.hashCode())).toList();
        TenantContext.runAsSystem(() -> QuarkusTransaction.requiringNew()
            .run(() -> hybrid.write(spec, List.of(items), sys, 1L, connector, endpoint)));
    }

    /** No Process on an Entity over the table: the refresh writes nothing more. */
    @Test
    void a_table_no_process_reads_through_an_entity_writes_none() throws Exception {
        file("erp", "k,st", "A,OK", "B,OK", "C,OK");
        file("erp", "k,st", "B,OK", "C,OK");
        assertThat(events(RowEventGate.ROW_LEFT)).isZero();
    }

    private long events(String type) {
        return scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE event_type = '" + type + "' AND entity LIKE '%" + id + "'");
    }

    private String table(String source) {
        return "t_left_" + source + "_" + id;
    }

    private StringBuilder manifest;

    private String source(String source, String map) {
        return "  - table: " + table(source) + "\n    map: " + map;
    }

    private StringBuilder entity(String name, String match, String... sources) {
        manifest = new StringBuilder("kind: Entity\nname: " + name + id + "\n" + match + "\nscopes: [left]\nsources:\n"
            + String.join("\n", sources) + "\n");
        if (!name.equals("Lot")) apply();
        return manifest;
    }

    private void apply() {
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml")
            .body(manifest.toString()).post("/api/entities/apply").then().statusCode(200);
    }

    private void process(String name, String when) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: left-%s }
            spec:
              scope: left
              on: { event: data.row.changed, table: connector.v_%s%s }
              when: [ "%s" ]
              emit: { type: decision.left, message: "decided" }
            """.formatted(name, name, id, when);
        execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES (1, 'left-"
            + name + "', '" + yaml.replace("'", "''") + "', 'left', 'connector.v_" + name + id + "', 'decision.left')");
        RowWatchFixture.observing(adminDs, 1, "left-" + name);
    }

    private void evaluate() {
        sweptByHand(adminDs, "process", consumer::tick);
        fanOut.drain(500);
    }

    /** The match value of each fused row decided, whose canonical key ends the decision's. */
    private List<String> decided() {
        return Jdbc.query(adminDs, "RowLeftSourceIT.decided", "SELECT payload ->> 'entity_key' FROM core.event_outbox "
            + "WHERE event_type = 'decision.left' ORDER BY id", ps -> { }, rs -> rs.getString(1).replaceFirst(".*:", ""));
    }

    /** One local file, the whole of its table, written then read by its connector's run. */
    private void file(String source, String header, String... rows) throws Exception {
        Path file = dir.resolve(source + ".csv");
        Files.writeString(file, header + "\n" + String.join("\n", rows) + "\n");
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(++stamp)));
        run(runs.computeIfAbsent(source, s -> connector(s, "csv-file", file.toString(), csv(s, file))));
    }

    private void run(UUID connector) {
        assertThat(engine.runSync(connector, new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Completed.class);
    }

    private static Map<String, Object> csv(String source, Path file) {
        Map<String, Object> config = new HashMap<>(Map.of("kind", "csv-file", "transport",
            Map.of("kind", "local", "path", file.toString()), "parser", Map.of("has_header", true),
            "refresh", Map.of("max_removed", "off")));
        // latest_by orders a number, and a csv column is text until it is typed
        if (source.equals("co2")) config.put("mapping", Map.of("cell", List.of(Map.of("parse-number", Map.of("column", "seq")))));
        return config;
    }

    private UUID connector(String source, String type, String path, Map<String, Object> config) {
        return TenantContext.callAsSystem(() -> QuarkusTransaction.requiringNew().call(() -> {
            Connector c = new Connector();
            c.setTenantId(1L);
            c.setName("left-" + source + "-" + id);
            c.setTypeId(type);
            c.setTags(List.of("left"));
            c.setConfig(config);
            connectors.persistAndFlush(c);
            ConnectorEndpoint ep = new ConnectorEndpoint();
            ep.setConnectorId(c.getId());
            ep.setTenantId(1L);
            ep.setName("default");
            ep.setMethod("GET");
            ep.setPath(path);
            ep.setEnabled(true);
            ep.setConfig(Map.of("name", "left_" + source + "_" + id));
            endpoints.persist(ep);
            return c.getId();
        }));
    }
}

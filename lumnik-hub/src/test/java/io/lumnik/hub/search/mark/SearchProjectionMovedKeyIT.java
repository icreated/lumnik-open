package io.lumnik.hub.search.mark;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.search.ProjectionSink;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.DynamicTableWriter;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.PromotedColumn;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.SqlType;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbWriter;
import io.lumnik.hub.search.ProjectionSinkGate;
import io.lumnik.hub.search.projection.ProjectionTickPaused;
import io.lumnik.hub.sql.TemporalText;
import io.lumnik.hub.testsupport.TenantReads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.exec;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.insertIdentity;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.joinEntityYaml;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.markedKeys;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.resolutionJoinEntityYaml;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.searchIndex;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.unique;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.yaml;
import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * #2863: a row rewritten in place under another key. The scan finds the key it has now; what the index knew it by is the
 * writer's to say, and without it the old document stays for good, the status `ready`, lag 0.
 */
@QuarkusTest
@ExtendWith(ProjectionTickPaused.class)
class SearchProjectionMovedKeyIT {

    private static final long TENANT = 2_863_001L;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject DynamicTableWriter dynamic;
    @Inject HybridJsonbWriter hybrid;
    @Inject UserTransaction utx;

    private static final UUID REST = UUID.randomUUID();
    private static final UUID PURGED = UUID.randomUUID();

    private final String n = String.valueOf(System.nanoTime());

    /** The standard build carries no Search provider, and without one no writer marks anything. */
    @BeforeEach
    void aProvider() {
        ProjectionSink sink = mock(ProjectionSink.class);
        QuarkusMock.installMockForType(new ProjectionSinkGate() {
            @Override public Optional<ProjectionSink> resolve() { return Optional.of(sink); }
        }, ProjectionSinkGate.class);
    }

    @Test
    void a_source_row_whose_match_key_changed_marks_the_key_it_left() throws Exception {
        String table = "t_mk_" + n;
        write(table, "v1", Map.of("num", 1, "code", "A-1", "name", "Alpha"), Map.of("num", 2, "code", "A-2", "name", "Beta"));
        String index = index("MovedKey" + n, """
            match: [code]
            scopes: [mk]
            sources:
              - table: %s
                map: { code: code, name: name }
            """.formatted(table), "name");

        write(table, "v2", Map.of("num", 1, "code", "B-1", "name", "Omega"), Map.of("num", 2, "code", "A-2", "name", "Gamma"));

        assertThat(marked(index)).as("the key left; A-2 kept its own, which the scan marks")
            .containsExactly(MatchKeyEncoding.encode(List.of("A-1")));
        assertThat(events(table)).as("no subscription: no event").isZero();
    }

    /** The key is encoded as the view writes it: a time beside a day is one value there (#1325), read in UTC. */
    @Test
    void the_key_left_is_written_as_the_view_writes_it() throws Exception {
        String table = "t_mkt_" + n;
        write(table, "v1", Map.of("num", 1, "at", Timestamp.from(Instant.parse("2026-07-01T14:30:00Z")), "qty", 12));
        String index = index("MovedTime" + n, """
            match: [at, qty]
            scopes: [mk]
            sources:
              - table: %s
                map: { at: at, qty: qty, num: num }
            """.formatted(table), "num");
        String key = Jdbc.transaction(adminDs, "key", (Jdbc.TxFunction<String>) c -> {
            TemporalText.utcSession(c);   // as the projection reads it
            TenantReads.name(c, TENANT);
            return Jdbc.queryOne(c, "key", "SELECT _canonical_key FROM connector.v_movedtime" + n, ps -> { },
                rs -> rs.getString(1)).orElseThrow();
        });

        write(table, "v2", Map.of("num", 1, "at", Timestamp.from(Instant.parse("2026-07-02T14:30:00Z")), "qty", 12));

        assertThat(marked(index)).containsExactly(key);
    }

    @Test
    void a_lookup_row_that_takes_another_key_marks_the_rows_of_the_key_it_left() throws Exception {
        String products = "t_mkp_" + n, lookup = "t_mkc_" + n;
        write(products, "p", Map.of("num", 1, "pid", "P1", "cid", "C1", "pname", "n1"),
            Map.of("num", 2, "pid", "P2", "cid", "C2", "pname", "n2"));
        write(lookup, "v1", Map.of("num", 7, "cid", "C1", "cname", "Pumps"));
        String entity = "MovedLookup" + n;
        String index = index(entity, joinEntityYaml(entity, products, lookup, "category_name").replaceFirst("(?s)^.*?\nmatch", "match"),
            "product_name");

        write(lookup, "v2", Map.of("num", 7, "cid", "C9", "cname", "Pumps"));

        assertThat(marked(index)).as("P1 loses its category").containsExactly(MatchKeyEncoding.encode(List.of("P1")));
    }

    @Test
    void a_lookup_row_that_takes_another_key_marks_the_resolved_entities_of_the_key_it_left() throws Exception {
        String products = "t_mkrp_" + n, lookup = "t_mkrc_" + n;
        write(products, "p", Map.of("num", 1, "pid", "P1", "cid", "C1", "pname", "n1"));
        write(lookup, "v1", Map.of("num", 7, "cid", "C1", "cname", "Pumps"));
        String entity = "MovedResolved" + n;
        String index = index(entity, resolutionJoinEntityYaml(entity, products, lookup, "category_name")
            .replaceFirst("(?s)^.*?\nscopes", "scopes"), "product_name");
        UUID resolved = UUID.randomUUID();
        insertIdentity(adminDs, TENANT, entity, products, "P1", resolved);

        write(lookup, "v2", Map.of("num", 7, "cid", "C9", "cname", "Pumps"));

        assertThat(marked(index)).containsExactly(resolved.toString());
    }

    @Test
    void a_rest_row_whose_match_key_changed_marks_the_key_it_left() throws Exception {
        String table = "t_mkh_" + n;
        exec(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + REST + "', " + TENANT
            + ", 'moved-key-" + n + "', 'rest-generic')");
        writeRest(table, "h1", Map.of("id", "1", "code", "A-1"));
        String index = index("MovedRest" + n, """
            match: [code]
            scopes: [mk]
            sources:
              - table: %s
                map: { code: code, external_id: ref }
            """.formatted(table), "ref");

        writeRest(table, "h2", Map.of("id", "1", "code", "B-1"));

        assertThat(marked(index)).containsExactly(MatchKeyEncoding.encode(List.of("A-1")));
        assertThat(events(table)).isZero();
    }

    /**
     * An index changes nothing in what a write does: each version of a key repeated in one page is written in turn, so the
     * endpoint that sent [another version, the stored one] owns the row, and its purge takes it (#2936 review).
     */
    @ParameterizedTest(name = "indexed: {0}")
    @ValueSource(booleans = {false, true})
    void a_key_sent_twice_in_a_page_leaves_the_row_to_the_endpoint_that_sent_it(boolean indexed) throws Exception {
        String table = "t_mkr_" + indexed + "_" + n;
        UUID connector = UUID.randomUUID(), first = UUID.randomUUID(), second = UUID.randomUUID();
        exec(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + connector + "', " + TENANT
            + ", 'repeated-" + indexed + "-" + n + "', 'rest-generic')");
        Map<String, Object> stored = Map.of("id", "1", "code", "A-1"), other = Map.of("id", "1", "code", "B-1");
        writeRest(table, connector, first, List.of("h1"), List.of(stored));
        String index = !indexed ? null : index("Repeated" + n, """
            match: [code]
            scopes: [mk]
            sources:
              - table: %s
                map: { code: code, external_id: ref }
            """.formatted(table), "ref");

        writeRest(table, connector, second, List.of("h2", "h1"), List.of(other, stored));

        assertThat(Jdbc.queryOne(adminDs, "row", "SELECT code || ' ' || endpoint_id FROM connector." + table, ps -> { },
            rs -> rs.getString(1))).contains("A-1 " + second);
        if (indexed) {
            assertThat(marked(index)).as("every key the row held on the way")
                .containsExactlyInAnyOrder(MatchKeyEncoding.encode(List.of("A-1")), MatchKeyEncoding.encode(List.of("B-1")));
        }
    }

    /** Search never fails a write: the marks refused, by a deadlock with the projection say, the row is written all the same. */
    @Test
    void a_mark_that_fails_leaves_the_write() throws Exception {
        String table = "t_mkf_" + n;
        write(table, "v1", Map.of("num", 1, "code", "A-1"));
        String index = index("MarkFails" + n, """
            match: [code]
            scopes: [mk]
            sources:
              - table: %s
                map: { code: code, num: num }
            """.formatted(table), "num");
        String refusal = "mk_refusal_" + n;
        exec(adminDs, "CREATE FUNCTION core." + refusal + "() RETURNS trigger LANGUAGE plpgsql AS "
            + "$$ BEGIN RAISE deadlock_detected; END $$");
        exec(adminDs, "CREATE TRIGGER " + refusal + " BEFORE INSERT ON core.search_projection_mark FOR EACH ROW WHEN "
            + "(NEW.search_index = '" + index + "') EXECUTE FUNCTION core." + refusal + "()");
        try {
            write(table, "v2", Map.of("num", 1, "code", "B-1"));
        } finally {
            exec(adminDs, "DROP FUNCTION core." + refusal + "() CASCADE");
        }
        assertThat(Jdbc.queryOne(adminDs, "row", "SELECT code FROM connector." + table, ps -> { }, rs -> rs.getString(1)))
            .contains("B-1");
        assertThat(marked(index)).isEmpty();
    }

    /** {@code lm endpoint purge} deletes rows, which no scan finds: every index over the table is marked whole. */
    @Test
    void a_purged_endpoint_marks_the_indexes_over_its_table() throws Exception {
        String table = "t_mkd_" + n;
        UUID endpoint = UUID.randomUUID();
        exec(adminDs, "INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES ('" + PURGED + "', " + TENANT
            + ", 'purged-" + n + "', 'rest-generic')");
        exec(adminDs, "INSERT INTO connector.connector_endpoint (id, connector_id, tenant_id, name, path, config) VALUES ('"
            + endpoint + "', '" + PURGED + "', " + TENANT + ", 'ep', '/', '{\"target\":{\"table\":\"connector." + table + "\"}}'::jsonb)");
        HybridJsonbSpec spec = new HybridJsonbSpec("connector." + table, "$.id",
            List.of(new PromotedColumn("code", "$.code", SqlType.TEXT, Optional.empty())), Optional.empty());
        runInTxAsSystem(utx, () -> hybrid.write(spec, List.of(Map.of("id", "1", "code", "A-1")), null,
            List.of(sys(table, "h1")), TENANT, PURGED, endpoint));
        String index = index("Purged" + n, """
            match: [code]
            scopes: [mk]
            sources:
              - table: %s
                map: { code: code, external_id: ref }
            """.formatted(table), "ref");
        String purge = "/api/platform/connectors/" + PURGED + "/endpoints/" + endpoint + "/purge";

        exec(adminDs, "DELETE FROM core.search_projection_mark WHERE search_index = '" + index + "'");   // the apply's own
        yaml(TENANT).post(purge + "?dryRun=true").then().statusCode(200);
        assertThat(removedMarks(index)).isZero();
        yaml(TENANT).post(purge).then().statusCode(200);
        assertThat(removedMarks(index)).isEqualTo(1);
    }

    private long removedMarks(String index) {
        return Jdbc.queryOne(adminDs, "marks", "SELECT count(*) FROM core.search_projection_mark WHERE tenant_id = " + TENANT
            + " AND search_index = '" + index + "' AND mark_kind = 'ALL' AND reason = 'source-rows-removed'", ps -> { },
            rs -> rs.getLong(1)).orElseThrow();
    }

    /** The marks the write itself made; the reconciler's tick marks under other reasons. */
    private List<String> marked(String index) throws Exception {
        return markedKeys(adminDs, TENANT, index, SearchProjectionRunHook.LEFT_REASON);
    }

    private String index(String entity, String body, String field) throws Exception {
        yaml(TENANT).body("kind: Entity\nname: " + entity + "\n" + body).post("/api/entities/apply").then().statusCode(200);
        String index = unique("moved-key");
        yaml(TENANT).body(searchIndex(index, entity, field)).post("/api/search-indexes/apply").then().statusCode(200);
        return index;
    }

    /** One batch into a table keyed by {@code num}, as a JDBC source with its primary key writes it. */
    @SafeVarargs
    private void write(String table, String version, Map<String, Object>... rows) throws Exception {
        MappingTarget.Table spec = new MappingTarget.Table("connector", table, true, MappingTarget.OnConflict.SKIP, List.of(),
            false, List.of("num"));
        List<Map<String, Object>> sys = List.of(rows).stream().map(r -> sys(table, version + r.get("num"))).toList();
        runInTxAsSystem(utx, () -> dynamic.write(spec, List.of(rows), sys, TENANT));
    }

    private void writeRest(String table, String hash, Map<String, Object> item) throws Exception {
        writeRest(table, REST, UUID.randomUUID(), List.of(hash), List.of(item));
    }

    private void writeRest(String table, UUID connector, UUID endpoint, List<String> hashes, List<Map<String, Object>> items)
        throws Exception {
        HybridJsonbSpec spec = new HybridJsonbSpec("connector." + table, "$.id",
            List.of(new PromotedColumn("code", "$.code", SqlType.TEXT, Optional.empty())), Optional.empty());
        runInTxAsSystem(utx, () -> hybrid.write(spec, items, null, hashes.stream().map(h -> sys(table, h)).toList(), TENANT,
            connector, endpoint));
    }

    private static Map<String, Object> sys(String table, String hash) {
        return Map.of("_row_hash", hash, "_tenant", TENANT, "_mapping", "mk_" + table, "_mapping_version", 1, "_source", "test");
    }

    private long events(String table) {
        return Jdbc.queryOne(adminDs, "events", "SELECT count(*) FROM core.event_outbox WHERE tenant_id = " + TENANT
            + " AND entity = 'connector." + table + "'", ps -> { }, rs -> rs.getLong(1)).orElseThrow();
    }
}

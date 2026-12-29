package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.period.PeriodSourceFixture;
import io.lumnik.hub.process.FusedRowReader.Fused;
import io.lumnik.hub.process.FusedRowReader.FusedKey;
import io.lumnik.hub.process.FusedRowReader.FusedView;
import io.lumnik.hub.sql.TemporalText;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2323: a row Process's baseline pages the keys of its Entity's view, then joins the page. The page of keys is read
 * from the sources alone, so a page costs what its size says; and it is the view's own page: the same keys, in the same
 * order, with the same rows, whatever the Entity fuses and joins and whichever tenant reads it.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class RowBaselinePageIT {

    private static final long T = 1L;
    private static final long OTHER = 2L;
    private static final String ORDERS = "connector.v_pgorder";
    private static final String LINES = "connector.v_pgline";
    private static final String COMMANDES = "connector.v_pccommande";   // the fixture's own Entity of orders

    /** Two sources fused on one key, a lookup table and a metric window joined: what a view does above its keys. */
    private static final String ORDERS_YAML = """
        kind: Entity
        name: PgOrder
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_pg_a
            map: { commande: commande, client: client, montant: montant }
          - table: t_pg_b
            map: { commande: commande, client: client, canal: canal }
        joins:
          - table: t_pg_clients
            from: client
            to: client
            map: { segment: segment }
          - metric: pc_echu
            on: { client: client }
            map: { echu: echu }
        """;

    /** A key of two columns, a text and a whole number, fused over two sources. */
    private static final String LINES_YAML = """
        kind: Entity
        name: PgLine
        scopes: [credit]
        match: [commande, ligne]
        sources:
          - table: t_pg_l1
            map: { commande: commande, ligne: ligne, qte: qte }
          - table: t_pg_l2
            map: { commande: commande, ligne: ligne }
        """;

    /** One table listed twice, each listing grouped by its own column. */
    private static final String TWICE_YAML = """
        kind: Entity
        name: PgTwice
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_pg_twice
            map: { order_no: commande }
          - table: t_pg_twice
            map: { alt_no: commande }
        """;

    @Inject PeriodSourceFixture fixture;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;
    @Inject FusedRowReader reader;
    @Inject EntityViewCompiler compiler;
    @Inject MatchIndexes matchIndexes;
    @Inject ObjectMapper json;

    @BeforeEach
    void seed() throws Exception {
        clean();
        fixture.seed();   // the metric pc_echu, its Entity and its view
        EntitySourceTableFixture.create(adminDs, T, "t_pg_a", "v_pgorder", "commande", "client", "montant numeric");
        EntitySourceTableFixture.create(adminDs, T, "t_pg_b", "v_pgorder", "commande", "client", "canal");
        EntitySourceTableFixture.create(adminDs, T, "t_pg_clients", "v_pgorder", "client", "segment");
        EntitySourceTableFixture.create(adminDs, T, "t_pg_l1", "v_pgline", "commande", "ligne int4", "qte numeric");
        EntitySourceTableFixture.create(adminDs, T, "t_pg_l2", "v_pgline", "commande", "ligne int8");
        fixture.applyEntity(ORDERS_YAML);
        fixture.applyEntity(LINES_YAML);
        EntitySourceTableFixture.create(adminDs, T, "t_pg_twice", "v_pgtwice", "order_no", "alt_no");
        EntitySourceTableFixture.insertSeries(adminDs, T, "t_pg_twice", "order_no, alt_no",
            "'O-' || lpad(g::text, 3, '0'), 'A-' || lpad(g::text, 3, '0')", 1, 40);
        fixture.applyEntity(TWICE_YAML);
        for (long tenant : new long[] {T, OTHER}) {
            // the same keys in both tenants, a different overlap in each: a key of one is never a key of the other
            int[][] a = tenant == T ? new int[][] {{1, 137}} : new int[][] {{50, 90}, {300, 310}};
            int[][] b = tenant == T ? new int[][] {{100, 160}} : new int[][] {{120, 200}};
            for (int[] r : a) rows("t_pg_a", tenant, r, "client, montant", "'C-' || (g % 7 + 1), g");
            for (int[] r : b) rows("t_pg_b", tenant, r, "client, canal", "'C-' || (g % 7 + 1), 'web'");
            for (int[] r : a) rows("t_pg_l1", tenant, r, "ligne, qte", "g % 3, g");
            for (int[] r : b) rows("t_pg_l2", tenant, r, "ligne", "g % 3");
            // a row with no key belongs to no fused row
            execSql(adminDs, "INSERT INTO connector.t_pg_a (tenant_id, commande, client) VALUES (" + tenant + ", NULL, 'C-1')");
        }
        for (int c = 1; c <= 7; c++) {
            execSql(adminDs, "INSERT INTO connector.t_pg_clients (tenant_id, client, segment) VALUES (" + T + ", 'C-" + c
                + "', 'S" + c % 2 + "')");
            fixture.owes("C-" + c, Integer.toString(c * 100));
        }
        fixture.publish();
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DROP VIEW IF EXISTS " + ORDERS + ", " + LINES + ", connector.v_pgtwice, connector.v_pghistory");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name IN ('pgorder', 'pgline', 'pgtwice', 'pghistory')");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_pg_a, connector.t_pg_b, connector.t_pg_clients, "
            + "connector.t_pg_l1, connector.t_pg_l2, connector.t_pg_twice, connector.t_pg_h1, connector.t_pg_h2");
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name LIKE 't_pg_%'");
        fixture.clean();
    }

    private void rows(String table, long tenant, int[] range, String columns, String values) {
        EntitySourceTableFixture.insertSeries(adminDs, tenant, table, "commande, " + columns,
            "'O-' || lpad(g::text, 3, '0'), " + values, range[0], range[1]);
    }

    /** Every page the baseline reads, from the first row, is the page the view's own {@code ORDER BY … LIMIT} reads. */
    @Test
    void theKeysPagedWithoutTheJoinsAreTheViewsOwnPages() {
        for (long tenant : new long[] {T, OTHER}) {
            FusedView view = view(ORDERS);
            EntityViewCompiler.KeysPage keys = keys(ORDERS);
            List<String> seen = new ArrayList<>();
            FusedKey after = null;
            for (;;) {
                List<Fused> page = reader.page(view, keys, after, 25, tenant);
                assertThat(page).as("tenant %d after %s", tenant, after)
                    .isEqualTo(viewPage(view, after, 25, tenant));
                if (page.isEmpty()) break;
                page.forEach(f -> seen.add(f.key().values().get(0)));
                after = page.get(page.size() - 1).key();
            }
            assertThat(seen).as("every key of the view, once, in order, of tenant %d only", tenant)
                .isEqualTo(strings("SELECT commande FROM " + ORDERS + " ORDER BY commande", tenant));
        }
        assertThat(strings("SELECT commande FROM " + ORDERS + " ORDER BY commande", T)).hasSize(160)
            .doesNotContain("O-300");
        assertThat(strings("SELECT commande FROM " + ORDERS + " ORDER BY commande", OTHER)).contains("O-300")
            .doesNotContain("O-001");
    }

    /** A table listed twice is grouped by each listing's own column: the page holds the keys of both, as the view does. */
    @Test
    void aTableListedTwiceIsPagedByEachListingsOwnColumn() {
        FusedView view = view("connector.v_pgtwice");
        EntityViewCompiler.KeysPage keys = keys("connector.v_pgtwice");
        FusedKey after = null;
        List<String> seen = new ArrayList<>();
        for (;;) {
            List<Fused> page = reader.page(view, keys, after, 25, T);
            assertThat(page).isEqualTo(viewPage(view, after, 25, T));
            if (page.isEmpty()) break;
            page.forEach(f -> seen.add(f.key().values().get(0)));
            after = page.get(page.size() - 1).key();
        }
        assertThat(seen).hasSize(80).contains("A-001", "O-040")
            .isEqualTo(strings("SELECT commande FROM connector.v_pgtwice ORDER BY commande", T));
    }

    @Test
    void aKeyOfTwoColumnsIsPagedAsTheViewPagesIt() {
        FusedView view = view(LINES);
        EntityViewCompiler.KeysPage keys = keys(LINES);
        for (long tenant : new long[] {T, OTHER}) {
            FusedKey after = null;
            int pages = 0;
            do {
                List<Fused> page = reader.page(view, keys, after, 17, tenant);
                assertThat(page).as("tenant %d after %s", tenant, after).isEqualTo(viewPage(view, after, 17, tenant));
                after = page.isEmpty() ? null : page.get(page.size() - 1).key();
                pages++;
            } while (after != null);
            assertThat(pages).as("a page of 17 over the tenant's lines").isGreaterThan(3);
        }
    }

    /**
     * The page costs what its size says, not what is left of the table: the rows its metric join reads, counted by the
     * plan, follow the page and not the 600 orders after its key.
     */
    @Test
    void aPageJoinsItsOwnRowsOnly() throws Exception {
        EntitySourceTableFixture.insertSeries(adminDs, T, "t_pc_commandes", "commande, client, echeance",
            "'P-' || lpad(g::text, 4, '0'), 'C-' || (g % 7 + 1), now()", 1, 600);
        execSql(adminDs, "ANALYZE connector.t_pc_commandes");
        FusedView view = view(COMMANDES);
        FusedKey after = new FusedKey(List.of("O-4"));   // the 600 come after it, the first of them its next

        EntityViewCompiler.KeysPage keys = keys(COMMANDES);
        JsonNode plan = explain(FusedRowReader.pageSql(view, keys, true), keys, after, 20, T);

        assertThat(metricPointRows(plan.get(0).get("Plan"))).as("rows of the metric's points the page read")
            .isLessThanOrEqualTo(5 * 20);
        assertThat(reader.page(view, keys, after, 20, T)).hasSize(20);
    }

    /**
     * The key page walks the managed index of each source, for a key two sources type differently ({@code int4} and
     * {@code int8}, fused as {@code bigint}): its order and its group are the index's own expression, so no source is
     * read whole and sorted. Asserted on the plan's node types.
     */
    @Test
    void theKeyPageWalksAnIndexOfEachSourceWhateverTheirTypes() throws Exception {
        for (String table : new String[] {"t_pg_l1", "t_pg_l2"})
            EntitySourceTableFixture.insertSeries(adminDs, T, table, "commande, ligne", "'Z-' || lpad(g::text, 6, '0'), g % 3", 1, 20_000);
        execSql(adminDs, "ANALYZE connector.t_pg_l1");
        execSql(adminDs, "ANALYZE connector.t_pg_l2");
        matchIndexes.ensureAll(matchIndexes.storedEntity(T, LINES).orElseThrow());
        EntityViewCompiler.KeysPage keys = keys(LINES);

        JsonNode plan = explain(keys.sql(true), keys, new FusedKey(List.of("Z-010000", "1")), 20, T);

        List<JsonNode> nodes = new ArrayList<>();
        flatten(plan.get(0).get("Plan"), nodes);
        for (String table : new String[] {"t_pg_l1", "t_pg_l2"}) {
            List<String> scans = nodes.stream().filter(n -> table.equals(n.path("Relation Name").asText()))
                .map(n -> n.path("Node Type").asText()).toList();
            assertThat(scans).as("the scans of %s: an index each, never the whole table", table)
                .isNotEmpty().allMatch(t -> t.startsWith("Index"));
        }
    }

    /** Two sources that keep their history, three versions of each key by three runs; the second read by event time. */
    private static final String HISTORY_YAML = """
        kind: Entity
        name: PgHistory
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_pg_h1
            map: { commande: commande, montant: montant }
          - table: t_pg_h2
            map: { commande: commande, canal: canal, vu_le: vu_le }
            latest_by: vu_le
        """;

    /**
     * #2748: over sources that keep every version of their rows, a page reads its own keys' rows and no others, first,
     * in the middle or last: it does not work out the current row of every key after it. The page is the view's own.
     */
    @Test
    void aPageOverAHistoryReadsItsOwnKeysAlone() throws Exception {
        int keys = 20_000;
        int size = 50;
        EntitySourceTableFixture.create(adminDs, T, "t_pg_h1", "v_pghistory", "id bigserial", "_run_id uuid", "commande", "montant numeric");
        EntitySourceTableFixture.create(adminDs, T, "t_pg_h2", "v_pghistory", "id bigserial", "_run_id uuid", "commande", "canal", "vu_le timestamptz");
        for (int version = 1; version <= 3; version++) {
            String run = "'" + new UUID(0, version) + "'::uuid, 'H-' || lpad(g::text, 6, '0'), ";
            EntitySourceTableFixture.insertSeries(adminDs, T, "t_pg_h1", "_run_id, commande, montant", run + "g * " + version, 1, keys);
            EntitySourceTableFixture.insertSeries(adminDs, T, "t_pg_h2", "_run_id, commande, canal, vu_le",
                run + "'c" + version + "', now() - " + version + " * interval '1 day'", 1, keys);
        }
        EntitySourceTableFixture.insertSeries(adminDs, OTHER, "t_pg_h1", "_run_id, commande, montant",
            "'" + new UUID(0, 9) + "'::uuid, 'H-' || lpad(g::text, 6, '0') || 'x', 1", 1, 100);
        fixture.applyEntity(HISTORY_YAML);
        matchIndexes.ensureAll(matchIndexes.storedEntity(T, "connector.v_pghistory").orElseThrow());
        execSql(adminDs, "ANALYZE connector.t_pg_h1");
        execSql(adminDs, "ANALYZE connector.t_pg_h2");
        FusedView view = view("connector.v_pghistory");
        EntityViewCompiler.KeysPage page = keys("connector.v_pghistory");

        FusedKey[] places = {null, new FusedKey(List.of("H-010000")), new FusedKey(List.of("H-019940"))};
        for (FusedKey after : places) {
            assertThat(reader.page(view, page, after, size, T)).as("the page after %s", after)
                .hasSize(size).isEqualTo(viewPage(view, after, size, T));
            JsonNode plan = explain(page.sql(after != null), page, after, size, T);
            List<JsonNode> nodes = new ArrayList<>();
            flatten(plan.get(0).get("Plan"), nodes);
            long read = nodes.stream().filter(n -> n.has("Relation Name"))
                .mapToLong(n -> (n.path("Actual Rows").asLong() + n.path("Rows Removed by Filter").asLong()) * n.path("Actual Loops").asLong()).sum();
            assertThat(read).as("rows of the two sources read for %d keys after %s: %s", size, after, plan)
                .isLessThanOrEqualTo(2L * 3 * (size + 1));
        }
        assertThat(reader.page(view, page, new FusedKey(List.of("H-019990")), size, T)).as("the last page, short").hasSize(10);
    }

    private static void flatten(JsonNode node, List<JsonNode> out) {
        out.add(node);
        for (JsonNode child : node.path("Plans")) flatten(child, out);
    }

    private static long metricPointRows(JsonNode node) {
        long rows = "metric_point".equals(node.path("Relation Name").asText())
            ? node.path("Actual Rows").asLong() * node.path("Actual Loops").asLong() : 0;
        for (JsonNode child : node.path("Plans")) rows += metricPointRows(child);
        return rows;
    }

    /** {@code EXPLAIN (ANALYZE, FORMAT JSON)} of {@code sql}, bound as {@code keys} binds a page, under the tenant's RLS. */
    private JsonNode explain(String sql, EntityViewCompiler.KeysPage keys, FusedKey after, int size, long tenant) {
        return readonly(tenant, c -> {
            try (PreparedStatement ps = c.prepareStatement("EXPLAIN (ANALYZE, FORMAT JSON) " + sql)) {
                keys.bind(ps, tenant, after == null ? null : after.values(), size);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return json.readTree(rs.getString(1));
                }
            }
        });
    }

    /** One read-only transaction on the {@code readonly} pool, as the baseline reads: the tenant's RLS, times in UTC. */
    private <R> R readonly(long tenant, Read<R> body) {
        return QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, tenant);
                TemporalText.utcSession(c);
                return body.on(c);
            } catch (SQLException | JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @FunctionalInterface
    private interface Read<R> {
        R on(Connection c) throws SQLException, JsonProcessingException;
    }

    private FusedView view(String view) {
        EntityManifest m = entity(view);
        return new FusedView(view, m.match(), EntityViewCompiler.matchColumnTypes(m, reader.catalog(m)));
    }

    private EntityViewCompiler.KeysPage keys(String view) {
        EntityManifest m = entity(view);
        return EntityViewCompiler.keysPage(m, reader.catalog(m));
    }

    private EntityManifest entity(String view) {
        return matchIndexes.storedEntity(T, view).orElseThrow();
    }

    /** The page as the view reads it on its own: the query the baseline ran before #2323, written out. */
    private List<Fused> viewPage(FusedView v, FusedKey after, int size, long tenant) {
        String keys = String.join(", ", v.matchColumns());
        StringBuilder sql = new StringBuilder("SELECT *");
        for (int i = 0; i < v.matchColumns().size(); i++) sql.append(", ").append(v.matchColumns().get(i)).append("::text AS _k").append(i);
        sql.append(" FROM ").append(v.view());
        if (after != null) {
            sql.append(" WHERE (").append(keys).append(") > (");
            for (int i = 0; i < v.matchColumns().size(); i++) sql.append(i == 0 ? "" : ", ").append("?::").append(v.matchTypes().get(i));
            sql.append(")");
        }
        sql.append(" ORDER BY ").append(keys).append(" LIMIT ?");
        return readonly(tenant, c -> {
            List<Fused> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                int next = 1;
                if (after != null) for (String value : after.values()) ps.setString(next++, value);
                ps.setInt(next, size);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> row = SourceRows.toMap(rs);
                        List<String> key = new ArrayList<>();
                        for (int i = 0; i < v.matchColumns().size(); i++) key.add((String) row.remove("_k" + i));
                        out.add(new Fused(new FusedKey(key), row));
                    }
                }
            }
            return out;
        });
    }

    private List<String> strings(String sql, long tenant) {
        return readonly(tenant, c -> {
            try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                List<String> out = new ArrayList<>();
                while (rs.next()) out.add(rs.getString(1));
                return out;
            }
        });
    }
}

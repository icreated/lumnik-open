package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricMutations.Digest;
import io.lumnik.hub.metric.MetricRefreshStore.Due;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Manual bench for #2150 (the spec's "measure before deciding"): how long a metric view takes to read at 100 k, 1 M
 * and 3 M rows, over a one-source entity and a two-source fused one, and what the Ask's dispute probe adds. It reports
 * numbers, it asserts no budget.
 *
 * <p>Named without a {@code Test}/{@code IT} suffix so no default run picks it up. It needs a database where the real
 * {@code lumnik_readonly} role exists, because each read runs as that role under RLS, as an Ask does; the plain
 * {@code %test} container has none. {@code loadtest/metric-bench.sh} starts a throwaway one and runs this class.
 *
 * <p>Arms, each read {@link #runs} times after {@value #WARMUP} warm-up reads, {@code p50}/{@code p95} in ms:
 * <ul>
 *   <li>{@code open}: {@code where status~cours}, a non-match column: on the fused entity the filter applies after
 *       the fusion's {@code GROUP BY}, so the whole tenant is read;</li>
 *   <li>{@code probe}: the Ask's second statement on the same view, {@code EXISTS (… WHERE _disputed > 0)};</li>
 *   <li>{@code match <=} ({@code order_no<=1000}) and {@code match =} ({@code order_no=500}): the match column, a
 *       text one as a CSV lands it, without then with an index {@code (tenant_id, order_no)} on each source table
 *       (#1990's shape);</li>
 *   <li>{@code materialised} (#2156): the {@code open} metric again with {@code materialize: true}, over the fused
 *       entity. Each tier times {@value #BUILDS} builds (an obligation, then one build and publish), then reads the
 *       published view and its probe as the other arms do.</li>
 *   <li>{@code mutations read} (#2168): {@link MetricMutations#read} over one table carrying {@code bench.mutations}
 *       ledger rows (default {@value #MUTATIONS}), once, after the tiers: see {@link #mutations}.</li>
 * </ul>
 */
@QuarkusTest
class MetricViewBench {

    static final int WARMUP = 2;
    /** Timed reads per arm; ten above a million rows, where one fused read takes seconds. */
    static int runs(int rows) {
        return rows > 1_000_000 ? 10 : 20;
    }
    static final String SCOPE = "bench2150";
    static final String A = "t_bench2150_a";
    static final String B = "t_bench2150_b";
    static final String ONE = "BenchOne2150";
    static final String FUSED = "BenchFused2150";
    /** The materialised arm's metric, over the fused entity. */
    static final String STORED = "benchfused2150_stored";
    /** Builds timed per tier, each answering an obligation of its own. */
    static final int BUILDS = 3;
    /** The mutations arm's ledger rows on one table, one per run: the spec's 50 ms question is asked at this size. */
    static final int MUTATIONS = 500_000;
    /** Of the mutations arm's runs, how many are Running: what the read subtracts. */
    static final int RUNNING = 5;
    /** Timed reads of the mutations arm. */
    static final int MUTATION_READS = 50;
    /** The mutations arm's connector, tenant 1's: its runs carry the ledger rows. */
    static final UUID MUTATING = UUID.fromString("00000000-0000-0000-0000-000021680201");

    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler metrics;
    @Inject MetricRefreshStore refreshes;
    @Inject MetricMaterializer materializer;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject AgroalDataSource defaultDs;

    @Test
    void readEveryArmAtEveryTier() throws Exception {
        List<Integer> tiers = Arrays.stream(System.getProperty("bench.tiers", "100000,1000000,3000000").split(","))
            .map(String::strip).map(Integer::parseInt).toList();
        clean();
        EntitySourceTableFixture.create(adminDs, A, "v_" + ONE.toLowerCase(Locale.ROOT), "order_no", "status",
            "amount numeric(18,4)", "segment");
        EntitySourceTableFixture.create(adminDs, B, "v_" + FUSED.toLowerCase(Locale.ROOT), "order_no",
            "amount numeric(18,4)");
        applyEntity(ONE, "  - table: " + A + "\n    map: { order_no: order_no, status: status, amount: amount, segment: segment }\n");
        applyEntity(FUSED, "  - table: " + A + "\n    map: { order_no: order_no, status: status, amount: amount, segment: segment }\n"
            + "  - table: " + B + "\n    map: { order_no: order_no, amount: amount }\n");
        for (String entity : List.of(ONE, FUSED)) {
            String e = entity.toLowerCase(Locale.ROOT);
            applyMetric(e + "_open", entity, "status~cours");
            applyMetric(e + "_slice", entity, "order_no<=1000");
            applyMetric(e + "_point", entity, "order_no=500");
        }
        applyMetric(STORED, FUSED, "status~cours", true);

        for (String v : List.of("v_" + ONE.toLowerCase(Locale.ROOT), "v_" + FUSED.toLowerCase(Locale.ROOT),
                "metric_" + FUSED.toLowerCase(Locale.ROOT) + "_open"))
            System.out.println("BENCH2150-VIEW " + v + ":\n" + viewDef(v));
        List<String> lines = new ArrayList<>();
        lines.add("| rows | entity | arm | reads | p50 ms | p95 ms | plan |");
        lines.add("|---|---|---|---|---|---|---|");
        try {
            for (int n : tiers) {
                seed(n);
                for (String entity : List.of(ONE, FUSED)) {
                    String e = entity.toLowerCase(Locale.ROOT);
                    String kind = entity.equals(ONE) ? "one-source" : "fused (2 sources)";
                    lines.add(row(n, kind, "open", "SELECT * FROM " + view(e + "_open")));
                    lines.add(row(n, kind, "probe (EXISTS _disputed)",
                        "SELECT EXISTS (SELECT 1 FROM " + view(e + "_open") + " WHERE \"_disputed\" > 0)"));
                    lines.add(row(n, kind, "match <=, no index", "SELECT * FROM " + view(e + "_slice")));
                    lines.add(row(n, kind, "match =, no index", "SELECT * FROM " + view(e + "_point")));
                }
                lines.add(build(n));
                lines.add(row(n, "fused (2 sources)", "materialised: read", "SELECT * FROM " + view(STORED)));
                lines.add(row(n, "fused (2 sources)", "materialised: probe (EXISTS _disputed)",
                    "SELECT EXISTS (SELECT 1 FROM " + view(STORED) + " WHERE \"_disputed\" > 0)"));
                sql("CREATE INDEX bench2150_a_order ON connector." + A + " (tenant_id, order_no)");
                sql("CREATE INDEX bench2150_b_order ON connector." + B + " (tenant_id, order_no)");
                sql("ANALYZE connector." + A);
                sql("ANALYZE connector." + B);
                for (String entity : List.of(ONE, FUSED)) {
                    String e = entity.toLowerCase(Locale.ROOT);
                    String kind = entity.equals(ONE) ? "one-source" : "fused (2 sources)";
                    lines.add(row(n, kind, "match <=, index", "SELECT * FROM " + view(e + "_slice")));
                    lines.add(row(n, kind, "match =, index", "SELECT * FROM " + view(e + "_point")));
                }
                sql("DROP INDEX connector.bench2150_a_order");
                sql("DROP INDEX connector.bench2150_b_order");
                System.out.println("BENCH2150 tier " + n + " done");
            }
            lines.addAll(mutations(Integer.getInteger("bench.mutations", MUTATIONS)));
        } finally {
            System.out.println("BENCH2150 RESULTS\n" + String.join("\n", lines));
            clean();
        }
    }

    /**
     * {@code n} orders for tenant 1 in the first source, each also in the second; one in a hundred disagrees on its
     * amount there, so the fused entity has disputes. Six status spellings, two of three "in progress".
     */
    private void seed(int n) {
        sql("TRUNCATE connector." + A + ", connector." + B);
        sql("INSERT INTO connector." + A + " (tenant_id, order_no, status, amount, segment) SELECT 1, g::text, "
            + "(ARRAY['En cours', 'encours', 'EN COURS ', 'fini', 'TERMINE ', 'BROUILLON'])[1 + g % 6], "
            + "(g % 500000) / 100.0, 'seg' || (g % 20) FROM generate_series(1, " + n + ") g");
        sql("INSERT INTO connector." + B + " (tenant_id, order_no, amount) SELECT 1, g::text, "
            + "(g % 500000) / 100.0 + CASE WHEN g % 100 = 0 THEN 1 ELSE 0 END FROM generate_series(1, " + n + ") g");
        sql("VACUUM ANALYZE connector." + A);
        sql("VACUUM ANALYZE connector." + B);
    }

    /** One arm: warm-up, then timed reads as {@code lumnik_readonly} under tenant 1, each in its own transaction. */
    private String row(int n, String entity, String arm, String select) throws SQLException {
        int runs = runs(n);
        long[] ms = new long[runs];
        String plan;
        try (Connection c = readonly(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            plan = plan(st, select);
            for (int i = 0; i < WARMUP + runs; i++) {
                long t0 = System.nanoTime();
                st.execute("SET LOCAL app.current_tenant = '1'");
                try (ResultSet rs = st.executeQuery(select)) {
                    while (rs.next()) rs.getObject(1);
                }
                c.commit();
                if (i >= WARMUP) ms[i - WARMUP] = (System.nanoTime() - t0) / 1_000_000;
            }
        }
        explainAnalyze(n, arm, select);
        Arrays.sort(ms);
        String line = "| " + n + " | " + entity + " | " + arm + " | " + runs + " | " + ms[runs / 2] + " | "
            + ms[(int) Math.ceil(runs * 0.95) - 1] + " | " + plan + " |";
        System.out.println("BENCH2150 " + line);
        return line;
    }

    /**
     * The materialised arm's build: {@value #BUILDS} times an obligation for tenant 1, then the worker's build and
     * publish of it, timed whole. p50 and the slowest; a build that does not publish names its outcome instead.
     */
    private String build(int n) {
        long[] ms = new long[BUILDS];
        for (int i = 0; i < BUILDS; i++) {
            int version = Jdbc.queryOne(adminDs, "MetricViewBench.version", "SELECT definition_version FROM "
                + "core.metric_manifest WHERE name = ?", ps -> ps.setString(1, STORED), rs -> rs.getInt(1)).orElseThrow();
            Jdbc.transaction(adminDs, "MetricViewBench.request", c -> {
                refreshes.request(c, 1L, STORED, version, "bench", null);
            });
            Due due = refreshes.due(MetricMaterializeScheduler.BATCH).stream()
                .filter(d -> d.metric().equals(STORED)).findFirst().orElseThrow();
            long t0 = System.nanoTime();
            MaterializeOutcome outcome = materializer.materialize(due);
            ms[i] = (System.nanoTime() - t0) / 1_000_000;
            if (outcome != MaterializeOutcome.PUBLISHED) {
                String line = "| " + n + " | fused (2 sources) | materialised: build | " + (i + 1) + " | "
                    + outcome.name().toLowerCase(Locale.ROOT) + " after " + ms[i] + " | | |";
                System.out.println("BENCH2150 " + line);
                return line;
            }
        }
        Arrays.sort(ms);
        String line = "| " + n + " | fused (2 sources) | materialised: build | " + BUILDS + " | " + ms[BUILDS / 2]
            + " | " + ms[BUILDS - 1] + " | (slowest) |";
        System.out.println("BENCH2150 " + line);
        return line;
    }

    /**
     * The mutations arm (#2168): {@code n} ledger rows on source A, one per run of one connector, {@value #RUNNING} of
     * them Running, read by {@link MetricMutations#read} as the build reads it: the default pool, bound to tenant 1. Timed
     * twice: with the tables analysed only, so the count reads its index through the heap, then vacuumed (index only).
     */
    private List<String> mutations(int n) {
        sql("INSERT INTO connector.connector (id, tenant_id, name, type_id, config, enabled, tags, sync_mode, skip_policy) "
            + "VALUES ('" + MUTATING + "', 1, 'bench2168', 'csv-file', '{}'::jsonb, true, ARRAY['" + SCOPE + "'], "
            + "'Incremental', '{\"type\":\"SkipUpTo\",\"maxSkips\":1}'::jsonb)");
        sql("INSERT INTO connector.connector_run (tenant_id, connector_id, status, sync_mode, triggered_by, started_at, "
            + "ended_at) SELECT 1, '" + MUTATING + "', CASE WHEN g <= " + RUNNING + " THEN 'Running' ELSE 'Completed' END, "
            + "'Incremental', 'bench', now(), CASE WHEN g <= " + RUNNING + " THEN NULL ELSE now() END "
            + "FROM generate_series(1, " + n + ") g");
        sql("INSERT INTO connector.run_table_mutation (tenant_id, run_id, table_schema, table_name, rows_written) "
            + "SELECT tenant_id, id, 'connector', '" + A + "', 1 FROM connector.connector_run "
            + "WHERE connector_id = '" + MUTATING + "'");
        sql("ANALYZE connector.connector_run");
        sql("ANALYZE connector.run_table_mutation");
        List<String> lines = new ArrayList<>();
        lines.add(mutationsRow(n, "mutations read, analysed"));
        sql("VACUUM ANALYZE connector.run_table_mutation");
        lines.add(mutationsRow(n, "mutations read, vacuumed"));
        return lines;
    }

    /** One timing of the mutations arm: warm-up, then {@value #MUTATION_READS} reads, each in its own transaction. */
    private String mutationsRow(int n, String arm) {
        List<String> tables = List.of("connector." + A);
        long[] us = new long[MUTATION_READS];
        Digest digest = null;
        for (int i = 0; i < WARMUP + MUTATION_READS; i++) {
            long[] elapsed = new long[1];
            digest = Jdbc.transaction(defaultDs, "MetricViewBench.mutations", c -> {
                TenantRlsScope.applyToOwnTransaction(c, 1L);
                long t0 = System.nanoTime();
                Digest d = MetricMutations.read(c, 1L, tables, Collections.emptySortedMap());
                elapsed[0] = (System.nanoTime() - t0) / 1_000;
                return d;
            });
            if (i >= WARMUP) us[i - WARMUP] = elapsed[0];
        }
        Arrays.sort(us);
        String line = "| " + n + " | ledger, one table | " + arm + " | " + MUTATION_READS + " | "
            + ms(us[MUTATION_READS / 2]) + " | " + ms(us[(int) Math.ceil(MUTATION_READS * 0.95) - 1]) + " | "
            + mutationsPlan(n, arm, tables) + "; counted " + digest.counts().get(tables.get(0)) + " |";
        System.out.println("BENCH2150 " + line);
        return line;
    }

    /** The mutations read's plan as it ran, into the log ({@code BENCH2150-PLAN}); its scan nodes, for the table. */
    private String mutationsPlan(int n, String arm, List<String> tables) {
        return Jdbc.transaction(defaultDs, "MetricViewBench.mutations plan", c -> {
            TenantRlsScope.applyToOwnTransaction(c, 1L);
            StringBuilder out = new StringBuilder("BENCH2150-PLAN " + n + " " + arm + ": " + MetricMutations.SQL);
            List<String> scans = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("EXPLAIN (ANALYZE, BUFFERS) " + MetricMutations.SQL)) {
                ps.setArray(1, c.createArrayOf("text", tables.toArray()));
                ps.setLong(2, 1L);
                ps.setLong(3, 1L);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String node = rs.getString(1);
                        out.append("\n  ").append(node);
                        String s = node.strip().replaceFirst("^->\\s*", "");
                        if (s.contains("Scan") && s.contains(" on ")) {
                            String kind = s.substring(0, s.indexOf("  (") < 0 ? s.length() : s.indexOf("  ("));
                            if (!scans.contains(kind)) scans.add(kind);
                        }
                    }
                }
            }
            System.out.println(out);
            return String.join(", ", scans);
        });
    }

    /** Microseconds as milliseconds, one decimal. */
    private static String ms(long us) {
        return String.format(Locale.ROOT, "%.1f", us / 1000.0);
    }

    /** Whether the plan reads a source by index or scans it whole: the scan nodes of {@code EXPLAIN}, deduplicated. */
    private static String plan(Statement st, String select) throws SQLException {
        st.execute("SET LOCAL app.current_tenant = '1'");
        List<String> scans = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("EXPLAIN " + select)) {
            while (rs.next()) {
                String node = rs.getString(1).strip().replaceFirst("^->\\s*", "");
                if (!node.contains("Scan")) continue;
                String kind = node.substring(0, node.indexOf(" on ") < 0 ? node.indexOf("Scan") + 4 : node.indexOf(" on "));
                if (!scans.contains(kind)) scans.add(kind);
            }
        }
        st.getConnection().commit();
        return String.join(", ", scans);
    }

    /** The plan as it ran, into the log only (prefixed {@code BENCH2150-PLAN}): where the time goes. */
    private void explainAnalyze(int n, String arm, String select) throws SQLException {
        try (Connection c = readonly(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("SET LOCAL app.current_tenant = '1'");
            StringBuilder out = new StringBuilder("BENCH2150-PLAN " + n + " " + arm + ": " + select);
            try (ResultSet rs = st.executeQuery("EXPLAIN (ANALYZE, BUFFERS) " + select)) {
                while (rs.next()) out.append("\n  ").append(rs.getString(1));
            }
            c.commit();
            System.out.println(out);
        }
    }

    private Connection readonly() throws SQLException {
        String url = ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String.class);
        return DriverManager.getConnection(url, System.getProperty("bench.readonly-user", "lumnik_readonly"),
            System.getProperty("bench.readonly-password", "lumnik_readonly_dev_password"));
    }

    private void applyEntity(String name, String sources) {
        String yaml = "kind: Entity\nname: " + name + "\nscopes: [" + SCOPE + "]\nmatch: [order_no]\nsources:\n" + sources;
        assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    private void applyMetric(String name, String entity, String where) {
        applyMetric(name, entity, where, false);
    }

    private void applyMetric(String name, String entity, String where, boolean materialize) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: %s
              title: Bench
              materialize: %s
              source:
                entity: %s
              where:
                - "%s"
              measures:
                open_amount: { sum: amount, unit: EUR }
                open_orders: { count: rows }
            """.formatted(name, SCOPE, materialize, entity, where);
        assertThat(metrics.apply(new MetricManifestParser().parse(yaml), yaml, null, 1L))
            .isInstanceOf(MetricApplyResult.Applied.class);
    }

    private String viewDef(String view) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT pg_get_viewdef('connector." + quoteIdent(view) + "'::regclass, true)")) {
            rs.next();
            return rs.getString(1);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String view(String metric) {
        return MetricCompiler.viewName(metric);
    }

    private void clean() {
        sql("DELETE FROM connector.connector WHERE id = '" + MUTATING + "'"); // cascades to its runs, their ledger rows
        sql("DROP VIEW IF EXISTS " + view(STORED));
        sql("DROP VIEW IF EXISTS " + MetricCompiler.computeViewName(STORED));
        sql("DELETE FROM core.metric_manifest WHERE name = '" + STORED + "'");
        sql("DELETE FROM core.metric_definition WHERE name = '" + STORED + "'");
        for (String entity : List.of(ONE, FUSED)) {
            String e = entity.toLowerCase(Locale.ROOT);
            for (String m : List.of(e + "_open", e + "_slice", e + "_point")) {
                sql("DROP VIEW IF EXISTS " + view(m));
                sql("DELETE FROM core.metric_manifest WHERE name = '" + m + "'");
                sql("DELETE FROM core.metric_definition WHERE name = '" + m + "'");
            }
            sql("DROP VIEW IF EXISTS connector." + quoteIdent("v_" + e));
            sql("DELETE FROM connector.entity_manifest WHERE name = '" + e + "'");
        }
        sql("DELETE FROM connector.dynamic_table WHERE table_name IN ('" + A + "', '" + B + "')");
        sql("DROP TABLE IF EXISTS connector." + A);
        sql("DROP TABLE IF EXISTS connector." + B);
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}

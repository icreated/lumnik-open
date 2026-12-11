package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.period.PeriodSourceFixture;
import io.lumnik.hub.process.RowBaseline.Step;
import io.lumnik.hub.sql.TemporalText;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #2323's measurement, a manual bench: named without a {@code Test}/{@code IT} suffix, as {@code MetricViewBench} is, so
 * no gate runs it; it reports numbers and asserts none. A row Process on an Entity of
 * {@code lumnik.scale.rows} orders (default 100,000) joining a metric of {@code lumnik.scale.groups} groups (default
 * 10,000), its baseline read page by page, once silent and once deciding. Each page's read and write are timed apart;
 * the lines {@code SCALE …} are the numbers, followed by the plan of the first and of the last page. The load of the
 * machine moves the seconds, never the ratio of the first page to the last.
 *
 * <pre>mvn verify -pl lumnik-hub -am -Dtest=NoSuchTest -Dit.test=RowBaselineScaleIT -Dlumnik.scale=true \
 *   -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false -Dquarkus.http.test-port=0</pre>
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class RowBaselineScaleBench {

    private static final long T = 1L;
    private static final String VIEW = "connector.v_pccommande";
    private static final long EVENT = 9_000_000_001L;   // a deciding run's event, never written

    @Inject PeriodSourceFixture fixture;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;
    @Inject FusedRowReader reader;
    @Inject MatchIndexes matchIndexes;
    @Inject RowBaseline baseline;

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name IN ('schist', 'scpair', 'scmix')");
        fixture.clean();
    }

    @Test
    void aPassOverTheEntityIsLinear() throws Exception {
        int rows = Integer.getInteger("lumnik.scale.rows", 100_000);
        int groups = Integer.getInteger("lumnik.scale.groups", 10_000);
        fixture.seed();
        execSql(adminDs, "DELETE FROM connector.t_pc_commandes");
        EntitySourceTableFixture.insertSeries(adminDs, T, "t_pc_commandes", "commande, client, echeance",
            "'O-' || lpad(g::text, 7, '0'), 'C-' || (g % " + groups + " + 1), now()", 1, rows);
        EntitySourceTableFixture.insertSeries(adminDs, T, "t_pc_factures", "facture, client, solde", "'F-' || g, 'C-' || g, g", 1, groups);
        execSql(adminDs, "ANALYZE connector.t_pc_commandes");
        execSql(adminDs, "ANALYZE connector.t_pc_factures");
        matchIndexes.ensureAll(matchIndexes.storedEntityHubwide(VIEW).orElseThrow());
        fixture.publish();   // the metric's build: one point a client
        execSql(adminDs, "ANALYZE connector.t_pc_commandes");
        execSql(adminDs, "ANALYZE core.metric_point");

        RowBaseline worker = (RowBaseline) ClientProxy.unwrap(baseline);
        UUID process = Jdbc.queryOne(adminDs, "RowBaselineScaleBench.process", "SELECT id FROM core.process_manifest WHERE "
            + "tenant_id = ? AND name = 'pc-silver'", ps -> ps.setLong(1, T), rs -> rs.getObject(1, UUID.class)).orElseThrow();
        Jdbc.transaction(adminDs, "RowBaselineScaleBench.silent", c -> {
            RowWatchStore.reset(c, T, process, "scale", "scale");
        });
        pass(worker, process, "silent", rows);
        Jdbc.transaction(adminDs, "RowBaselineScaleBench.deciding", c -> {
            RowWatchStore.rearm(c, T, process, "scale", "scale", EVENT);
        });
        decidingPages(worker, process, rows);
    }

    private static final String HISTORY_YAML = """
        kind: Entity
        name: ScHist
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_sc_h1
            map: { commande: commande, qte: qte }
          - table: t_sc_h2
            map: { commande: commande }
        """;

    private static final String PAIRS_YAML = """
        kind: Entity
        name: ScPair
        scopes: [credit]
        match: [a, b]
        sources:
          - table: t_sc_p1
            map: { a: a, b: b, v: v }
          - table: t_sc_p2
            map: { a: a, b: b }
        """;

    /**
     * Item 7: a history source (a table with {@code id} and {@code _run_id}) is read through a window over the whole table,
     * so each key page scans it. The first and the last page of the key page, at {@code lumnik.scale.keys} rows.
     */
    @Test
    void aHistorySourceKeyPage() throws Exception {
        int n = Integer.getInteger("lumnik.scale.keys", 20_000);
        fixture.seed();
        EntitySourceTableFixture.create(adminDs, T, "t_sc_h1", "v_schist", "id bigint generated always as identity", "_run_id bigint",
            "commande", "qte numeric");
        EntitySourceTableFixture.create(adminDs, T, "t_sc_h2", "v_schist", "commande");
        EntitySourceTableFixture.insertSeries(adminDs, T, "t_sc_h1", "_run_id, commande, qte", "1 + g % 2, 'H-' || lpad((g / 2)::text, 7, '0'), g", 1, n);
        EntitySourceTableFixture.insertSeries(adminDs, T, "t_sc_h2", "commande", "'H-' || lpad(g::text, 7, '0')", 1, n / 2);
        fixture.applyEntity(HISTORY_YAML);
        keyPages("history", "connector.v_schist", n / 2);
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_schist");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_sc_h1, connector.t_sc_h2");
    }

    private static final String MIXED_YAML = """
        kind: Entity
        name: ScMix
        scopes: [credit]
        match: [commande]
        sources:
          - table: t_sc_m1
            map: { commande: commande, qte: qte }
          - table: t_sc_m2
            map: { commande: commande }
        """;

    /**
     * A key fused to text across mixed types (a whole number beside text): the number's branch orders by {@code col::text},
     * which the managed index on the bare column cannot serve. The first and the last page, at {@code lumnik.scale.keys} rows.
     */
    @Test
    void aKeyFusedToTextAcrossMixedTypes() throws Exception {
        int n = Integer.getInteger("lumnik.scale.keys", 20_000);
        fixture.seed();
        EntitySourceTableFixture.create(adminDs, T, "t_sc_m1", "v_scmix", "commande int4", "qte numeric");
        EntitySourceTableFixture.create(adminDs, T, "t_sc_m2", "v_scmix", "commande");
        EntitySourceTableFixture.insertSeries(adminDs, T, "t_sc_m1", "commande, qte", "g, g", 1, n);
        EntitySourceTableFixture.insertSeries(adminDs, T, "t_sc_m2", "commande", "(g + " + n + ")::text", 1, n / 2);
        fixture.applyEntity(MIXED_YAML);
        keyPages("mixed", "connector.v_scmix", n + n / 2);
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_scmix");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_sc_m1, connector.t_sc_m2");
    }

    /** Item 8: a key of two columns over sparse combinations: the rows the per-column {@code = ANY} reads against the page. */
    @Test
    void aKeyOfTwoColumnsOverSparseCombinations() throws Exception {
        int n = Integer.getInteger("lumnik.scale.keys", 20_000);
        fixture.seed();
        EntitySourceTableFixture.create(adminDs, T, "t_sc_p1", "v_scpair", "a", "b int8", "v numeric");
        EntitySourceTableFixture.create(adminDs, T, "t_sc_p2", "v_scpair", "a", "b int8");
        EntitySourceTableFixture.insertSeries(adminDs, T, "t_sc_p1", "a, b, v", "'A-' || (g % 3), (g / 3 + (g % 3) * 1000) % 7000, g", 1, n);
        EntitySourceTableFixture.insertSeries(adminDs, T, "t_sc_p2", "a, b", "'A-' || (g % 3), (g / 3 + (g % 3) * 1500) % 7000", 1, n / 2);
        fixture.applyEntity(PAIRS_YAML);
        keyPages("pairs", "connector.v_scpair", n);
        overRead();
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_scpair");
        execSql(adminDs, "DROP TABLE IF EXISTS connector.t_sc_p1, connector.t_sc_p2");
    }

    /**
     * Over every page of the key page of {@code t_sc_p1}: the rows the per-column {@code = ANY} reads (what the view read
     * pushes into the source) against the rows of the page's exact tuples. Printed in total and for the worst page.
     */
    private void overRead() throws Exception {
        EntityManifest m = matchIndexes.storedEntity(T, "connector.v_scpair").orElseThrow();
        EntityViewCompiler.KeysPage keys = EntityViewCompiler.keysPage(m, reader.catalog(m));
        FusedRowReader.FusedView v = new FusedRowReader.FusedView("connector.v_scpair", m.match(), List.of("text", "bigint"));
        int size = 500;
        long superset = 0, exact = 0, worst = 0, worstExact = 0, pages = 0;
        FusedRowReader.FusedKey after = null;
        while (true) {
            List<FusedRowReader.Fused> page = reader.page(v, keys, after, size, T);
            if (page.isEmpty()) break;
            FusedRowReader.FusedKey from = after;
            long[] counts = QuarkusTransaction.requiringNew().call(() -> {
                try (Connection c = readonlyDs.getConnection()) {
                    TenantRlsScope.applyTo(c, T);
                    String sql = "WITH page AS (" + keys.sql(from != null) + ") SELECT "
                        + "(SELECT count(*) FROM connector.t_sc_p1 WHERE a IN (SELECT a FROM page) AND b IN (SELECT b FROM page)), "
                        + "(SELECT count(*) FROM connector.t_sc_p1 WHERE (a, b) IN (SELECT a, b FROM page))";
                    try (PreparedStatement ps = c.prepareStatement(sql)) {
                        keys.bind(ps, T, from == null ? null : from.values(), size);
                        try (ResultSet rs = ps.executeQuery()) {
                            rs.next();
                            return new long[] {rs.getLong(1), rs.getLong(2)};
                        }
                    }
                }
            });
            superset += counts[0];
            exact += counts[1];
            pages++;
            if (counts[0] - counts[1] > worst) { worst = counts[0] - counts[1]; worstExact = counts[1]; }
            after = page.get(page.size() - 1).key();
        }
        System.out.printf("SCALE two-column over-read: pages=%d rows_read=%d rows_exact=%d ratio=%.3f worst_page_extra=%d (of %d exact)%n",
            pages, superset, exact, (double) superset / exact, worst, worstExact);
    }

    /** Pages a view's keys end to end as the baseline does, then prints the first and the last page's time and plan. */
    private void keyPages(String arm, String view, int keysInView) throws Exception {
        EntityManifest m = matchIndexes.storedEntity(T, view).orElseThrow();
        matchIndexes.ensureAll(m);
        EntityViewCompiler.Sources sources = reader.catalog(m);
        for (EntityManifest.Source s : m.sources()) execSql(adminDs, "ANALYZE connector." + s.table());
        FusedRowReader.FusedView v = new FusedRowReader.FusedView(view, m.match(), EntityViewCompiler.matchColumnTypes(m, sources));
        EntityViewCompiler.KeysPage keys = EntityViewCompiler.keysPage(m, sources);
        int size = 500;
        List<FusedRowReader.FusedKey> afters = new ArrayList<>();
        List<Long> ms = new ArrayList<>();
        FusedRowReader.FusedKey after = null;
        while (true) {
            long t0 = System.nanoTime();
            List<FusedRowReader.Fused> page = reader.page(v, keys, after, size, T);
            ms.add((System.nanoTime() - t0) / 1_000_000);
            if (page.isEmpty()) break;
            afters.add(after);
            after = page.get(page.size() - 1).key();
        }
        int last = afters.size() - 1;
        System.out.printf("SCALE %s keys=%d pages=%d first3_ms=%s last3_ms=%s%n", arm, keysInView, afters.size(),
            ms.subList(0, 3), ms.subList(Math.max(0, last - 2), last + 1));
        for (int i : new int[] {0, last}) {
            System.out.println("SCALE plan of " + arm + " page " + i + "\n"
                + String.join("\n", explain(FusedRowReader.pageSql(v, keys, afters.get(i) != null), keys, afters.get(i), size)));
        }
    }

    private void pass(RowBaseline worker, UUID process, String mode, int rows) throws Exception {
        RowBaseline.Run run = worker.start(worker.claim(process).orElseThrow());
        List<FusedRowReader.FusedKey> afters = new ArrayList<>();
        List<long[]> times = new ArrayList<>();
        long start = System.nanoTime();
        Step step;
        do {
            afters.add(run.afterKey);
            Timed t = timed(worker, run);
            times.add(new long[] {t.readMs(), t.writeMs()});
            step = t.step();
        } while (step == Step.MORE);
        long total = (System.nanoTime() - start) / 1_000_000;
        int n = times.size() - 1;   // the last page is empty when the rows are a whole number of pages
        System.out.printf("SCALE %s pages=%d total_ms=%d%n", mode, times.size(), total);
        System.out.printf("SCALE %s first10_mean_ms read=%d write=%d | last10_mean_ms read=%d write=%d | median_ms read=%d write=%d%n",
            mode, mean(times, 0, 10, 0), mean(times, 0, 10, 1), mean(times, n - 10, n, 0), mean(times, n - 10, n, 1),
            median(times, 0), median(times, 1));
        for (int i : new int[] {0, n}) {
            System.out.println("SCALE plan of page " + i + " (" + mode + ")\n" + String.join("\n", explain(worker, run, afters.get(i))));
        }
    }

    private record Timed(long readMs, long writeMs, Step step) {}

    private Timed timed(RowBaseline worker, RowBaseline.Run run) {
        long t0 = System.nanoTime();
        List<RowBaseline.Row> page = worker.read(run);
        long t1 = System.nanoTime();
        Step step = worker.write(run, page);
        long t2 = System.nanoTime();
        return new Timed((t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000, step);
    }

    private static long mean(List<long[]> times, int from, int to, int column) {
        return (long) times.subList(Math.max(0, from), Math.max(1, Math.min(to, times.size()))).stream()
            .mapToLong(t -> t[column]).average().orElse(0);
    }

    private static long median(List<long[]> times, int column) {
        return times.stream().mapToLong(t -> t[column]).sorted().skip(times.size() / 2).findFirst().orElse(0);
    }

    /**
     * A deciding pass is read at a few places of its keys, three pages each, the page's write sampled every 2 ms for
     * what its thread is doing: the holds, the rows read again, the decisions written, the rest.
     */
    private void decidingPages(RowBaseline worker, UUID process, int rows) throws Exception {
        for (int percent : new int[] {0, 25, 50, 75, 95}) {
            RowBaseline.Run run = worker.start(worker.claim(process).orElseThrow());
            run.afterKey = percent == 0 ? null : new FusedRowReader.FusedKey(List.of(String.format("O-%07d", rows / 100 * percent)));
            for (int page = 0; page < 3; page++) {
                long t0 = System.nanoTime();
                List<RowBaseline.Row> read = worker.read(run);
                long t1 = System.nanoTime();
                Sampler sampler = new Sampler(Thread.currentThread());
                sampler.start();
                worker.write(run, read);
                sampler.stop();
                long t2 = System.nanoTime();
                System.out.printf("SCALE deciding at=%d%% page=%d read_ms=%d write_ms=%d write_share=%s%n", percent, page,
                    (t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000, sampler.shares());
            }
            Jdbc.transaction(adminDs, "RowBaselineScaleBench.release", c -> {
                RowWatchStore.release(c, T, process, run.claim.token());
            });
        }
    }

    /** What a thread does, counted by the first of a list of frames its stack holds. */
    private static final class Sampler {
        private static final String[][] PHASES = {
            {"holds", "RowWatchStore.lockSubject", "RowWatchStore.hold"},
            {"reread_by_key", "FusedRowReader.readAll"},
            {"evidence", "MetricJoinEvidence"},
            {"emit", "ProcessConsumer.emit"},
            {"keep", "RowWatchStore.keep"},
            {"states", "RowWatchStore.states"},
            {"renew", "RowWatchStore.renew"}};
        private final Thread target;
        private final Map<String, Integer> counts = new TreeMap<>();
        private volatile boolean running = true;
        private Thread sampler;

        Sampler(Thread target) {
            this.target = target;
        }

        void start() {
            sampler = new Thread(() -> {
                while (running) {
                    String phase = "other";
                    StackTraceElement[] stack = target.getStackTrace();
                    search:
                    for (String[] p : PHASES) {
                        for (StackTraceElement e : stack) {
                            String frame = e.getClassName() + "." + e.getMethodName();
                            for (int i = 1; i < p.length; i++) if (frame.contains(p[i])) { phase = p[0]; break search; }
                        }
                    }
                    counts.merge(phase, 1, Integer::sum);
                    try { Thread.sleep(2); } catch (InterruptedException e) { return; }
                }
            });
            sampler.setDaemon(true);
            sampler.start();
        }

        void stop() throws InterruptedException {
            running = false;
            sampler.join();
        }

        String shares() {
            int total = counts.values().stream().mapToInt(Integer::intValue).sum();
            StringBuilder out = new StringBuilder();
            counts.forEach((k, v) -> out.append(k).append('=').append(100 * v / Math.max(1, total)).append("% "));
            return out.toString().trim();
        }
    }

    private List<String> explain(RowBaseline worker, RowBaseline.Run run, FusedRowReader.FusedKey after) {
        String sql = FusedRowReader.pageSql(run.reading.view(), run.reading.keys(), after != null);
        return explain(sql, run.reading.keys(), after, worker.pageSize);
    }

    private List<String> explain(String sql, EntityViewCompiler.KeysPage keys, FusedRowReader.FusedKey after, int size) {
        return QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, T);
                TemporalText.utcSession(c);
                try (PreparedStatement ps = c.prepareStatement("EXPLAIN (ANALYZE, BUFFERS) " + sql)) {
                    keys.bind(ps, T, after == null ? null : after.values(), size);
                    List<String> lines = new ArrayList<>();
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) lines.add(rs.getString(1));
                    }
                    return lines;
                }
            }
        });
    }
}

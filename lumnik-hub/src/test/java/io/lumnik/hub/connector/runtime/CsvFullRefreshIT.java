package io.lumnik.hub.connector.runtime;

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
import io.lumnik.hub.testsupport.LockWaits;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;

import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #1195: a local csv connector reading ONE plain file holds the source's state, so a run that read
 * the whole file and succeeded removes the rows the file no longer holds — guarded. A drop folder (a
 * glob) and a file the run did not re-read never remove anything.
 */
@QuarkusTest
class CsvFullRefreshIT {

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private List<String> codes(String table) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT code || '=' || label FROM connector." + table
                 + " WHERE tenant_id = 1 ORDER BY code, id")) {
            List<String> out = new ArrayList<>();
            while (rs.next()) out.add(rs.getString(1));
            return out;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private UUID seed(String path, String table, Map<String, Object> refresh) {
        return seed(path, table, refresh, Map.of());
    }

    private UUID seed(String path, String table, Map<String, Object> refresh, Map<String, Object> extra) {
        Map<String, Object> transport = Map.of("kind", "local", "path", path);
        return TenantContext.callAsSystem(() -> {
            try {
                utx.begin();
                var c = new Connector();
                c.setTenantId(1L); c.setName("refresh-" + System.nanoTime()); c.setTypeId("csv-file");
                Map<String, Object> config = new HashMap<>(Map.of(
                    "kind", "csv-file", "transport", transport, "parser", Map.of("has_header", true)));
                if (refresh != null) config.put("refresh", refresh);
                config.putAll(extra);
                c.setConfig(config);
                connectors.persist(c); connectors.flush();
                var ep = new ConnectorEndpoint();
                ep.setConnectorId(c.getId()); ep.setTenantId(1L); ep.setName("default");
                ep.setMethod("GET"); ep.setPath(path); ep.setEnabled(true);
                ep.setConfig(Map.of("name", table));
                endpoints.persist(ep);
                utx.commit();
                return c.getId();
            } catch (Exception e) {
                try { utx.rollback(); } catch (Exception _) { /* no transaction to roll back */ }
                throw new RuntimeException(e);
            }
        });
    }

    private static int stamp = 0;

    /** Writes the file and moves its modification time forward, so the reader sees a new version. */
    private static void write(Path file, String... rows) throws Exception {
        Files.writeString(file, "code,label\n" + String.join("\n", rows) + (rows.length > 0 ? "\n" : ""));
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(++stamp)));
    }

    private RunStatus run(UUID id) {
        return engine.runSync(id, new RunTrigger.Manual(1L));
    }

    private static List<String> rows(int n) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(String.format("C%02d,v", i));
        return out;
    }

    /** records_in and files_unchanged of the connector's latest run. */
    private long[] latestRun(UUID id) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT records_in, files_unchanged FROM connector.connector_run "
                 + "WHERE connector_id = '" + id + "' ORDER BY ended_at DESC NULLS LAST, started_at DESC LIMIT 1")) {
            rs.next();
            return new long[] {rs.getLong(1), rs.getLong(2)};
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** records_removed of the connector's latest run: what `lm run get` reports as removed. */
    private long removed(UUID id) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT records_removed FROM connector.connector_run "
                 + "WHERE connector_id = '" + id + "' ORDER BY ended_at DESC NULLS LAST, started_at DESC LIMIT 1")) {
            rs.next();
            return rs.getLong(1);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** #1371: a copy that keeps the mtime (docker cp, cp -p, rsync -t) and the size — the bytes decide. */
    @Test
    void a_file_replaced_with_the_same_size_and_mtime_is_read_again(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        FileTime kept = FileTime.from(Instant.parse("2026-02-01T00:00:00Z"));
        Files.writeString(file, "code,label\nA1,x\n");
        Files.setLastModifiedTime(file, kept);
        String table = "refresh_same_stat_" + Long.toHexString(System.nanoTime());
        UUID id = seed(file.toString(), table, null);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        Files.writeString(file, "code,label\nA1,y\n");
        Files.setLastModifiedTime(file, kept);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(latestRun(id)[0]).isEqualTo(1);
        assertThat(codes("t_" + table)).containsExactly("A1=y");
    }

    /** #1371: a run that reads nothing because the file did not change says so. */
    @Test
    void an_unchanged_file_is_counted_on_the_run_that_skipped_it(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, rows(3).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_counted_" + Long.toHexString(System.nanoTime()), null);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(latestRun(id)).containsExactly(3, 0);

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(latestRun(id)).containsExactly(0, 1);
    }

    @Test
    void a_row_removed_from_the_file_leaves_the_table(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, rows(10).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_removed", null);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        List<String> nine = rows(10).subList(0, 9);
        write(file, nine.toArray(String[]::new));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(codes("t_refresh_removed")).hasSize(9).doesNotContain("C09=v");
        assertThat(removed(id)).isEqualTo(1);
    }

    @Test
    void a_changed_value_is_not_reported_as_a_removed_row(@TempDir Path dir) throws Exception {
        // #1544: a changed row is one version met and one unmet. The old version goes, but the source
        // still holds the row: the run must not say it lost one.
        Path file = dir.resolve("ref.csv");
        write(file, rows(10).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_one_changed", null);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        List<String> changed = new ArrayList<>(rows(10));
        changed.set(3, "C03,w");
        write(file, changed.toArray(String[]::new));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(codes("t_refresh_one_changed")).hasSize(10).contains("C03=w").doesNotContain("C03=v");
        assertThat(removed(id)).isZero();
    }

    @Test
    void a_row_lost_beside_a_changed_one_counts_once(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, rows(10).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_lost_and_changed", null);
        run(id);

        List<String> next = new ArrayList<>(rows(10).subList(0, 9));
        next.set(3, "C03,w");
        write(file, next.toArray(String[]::new));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(codes("t_refresh_lost_and_changed")).hasSize(9).contains("C03=w").doesNotContain("C09=v");
        assertThat(removed(id)).isEqualTo(1);
    }

    @Test
    void a_row_another_connector_landed_in_the_table_is_never_removed(@TempDir Path dir) throws Exception {
        // #1199 tolerates a sharing that predates the refusal of a second writer: its rows are not
        // this file's to remove, nor to count against the threshold
        Path file = dir.resolve("ref.csv");
        write(file, rows(10).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_shared", null);
        run(id);
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO connector.t_refresh_shared (_row_hash, _source, tenant_id, code, label) "
                + "VALUES ('legacy-other', 'jdbc:other', 1, 'X99', 'kept')");
        }

        write(file, rows(10).subList(0, 9).toArray(String[]::new));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(codes("t_refresh_shared")).hasSize(10).contains("X99=kept").doesNotContain("C09=v");
    }

    @Test
    void a_value_that_reverts_shows_its_reverted_value(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        List<String> base = rows(9);
        List<String> a = new ArrayList<>(base); a.add("K,A");
        List<String> b = new ArrayList<>(base); b.add("K,B");
        write(file, a.toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_revert", null);
        run(id);
        write(file, b.toArray(String[]::new));
        run(id);
        write(file, a.toArray(String[]::new));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(codes("t_refresh_revert")).contains("K=A").doesNotContain("K=B").hasSize(10);
    }

    @Test
    void a_refresh_that_changes_every_value_is_not_a_removal(@TempDir Path dir) throws Exception {
        // #1195 review: every row of a new export can differ (a date the export stamps on each
        // line). The table does not shrink, so the guard has nothing to say: the old versions go.
        Path file = dir.resolve("ref.csv");
        write(file, rows(10).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_churn", null);
        run(id);

        write(file, rows(10).stream().map(r -> r.replace(",v", ",w")).toArray(String[]::new));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(codes("t_refresh_churn")).hasSize(10).allMatch(c -> c.endsWith("=w"));
        assertThat(removed(id)).isZero();
    }

    @Test
    void a_run_with_rows_it_could_not_read_removes_nothing(@TempDir Path dir) throws Exception {
        // #1195 review: a row dead-lettered this run is still in the file; its last good version must
        // not be removed because the parser could not read the new one.
        Path file = dir.resolve("ref.csv");
        write(file, rows(10).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_dlq", null);
        run(id);

        List<String> broken = new ArrayList<>(rows(10).subList(0, 9));
        broken.add("C09,v,unexpected,extra");
        write(file, broken.toArray(String[]::new));
        RunStatus refused = run(id);

        assertThat(refused).isInstanceOf(RunStatus.Failed.class);
        assertThat(((RunStatus.Failed) refused).message()).contains("dead letter").contains("nothing was removed");
        assertThat(codes("t_refresh_dlq")).hasSize(10).contains("C09=v");
    }

    @Test
    void a_row_validate_row_drops_removes_nothing_and_the_message_says_so(@TempDir Path dir) throws Exception {
        // #1253: a declared validation drop is not an unreadable row, but it is still a row of the file
        // whose last good version must not go; the refusal names it and the gesture.
        Path file = dir.resolve("ref.csv");
        write(file, "C1,Acme Corp", "C2,");
        UUID id = seed(file.toString(), "refresh_validate", null, Map.of("mapping", Map.of("row",
            List.of(Map.of("validate-row", Map.of("required", List.of("code", "label")))))));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        write(file, "C1,Acme SA", "C2,");
        RunStatus refused = run(id);

        assertThat(refused).isInstanceOf(RunStatus.Failed.class);
        assertThat(((RunStatus.Failed) refused).message()).endsWith("): a full refresh removes"
            + " nothing while a row of the file is in the dead letters, whatever its reason (unreadable, dropped"
            + " by validate-row…) — nothing was removed. Fix the cause each dead letter reports"
            + " (lm dlq get <id>) and run again.");
        // #2268: the refused run's new version of C1 is never published
        assertThat(codes("t_refresh_validate")).containsExactly("C1=Acme Corp");
    }

    /** The latest run's id. */
    private UUID latestRunId(UUID connector) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT id FROM connector.connector_run WHERE connector_id = '" + connector
                 + "' ORDER BY ended_at DESC NULLS LAST, started_at DESC LIMIT 1")) {
            rs.next();
            return (UUID) rs.getObject(1);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** What a run left for the readers to see: its mutation-ledger rows (the metric sweep's signal) and its row events. */
    private long[] traces(UUID run) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT (SELECT count(*) FROM connector.run_table_mutation WHERE run_id = '"
                 + run + "'), (SELECT count(*) FROM core.event_outbox WHERE event_type = 'data.row.changed' AND payload->>'run_id' = '"
                 + run + "')")) {
            rs.next();
            return new long[] {rs.getLong(1), rs.getLong(2)};
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void a_refused_run_publishes_nothing_and_the_next_one_judges_the_accepted_state(@TempDir Path dir) throws Exception {
        // #2268: a run the guard refuses wrote its chunks on the way; none of it may reach a reader, and the next run's
        // ratio is taken on the table as the last accepted run left it.
        Path file = dir.resolve("ref.csv");
        write(file, "C1,a", "C2,b", "C3,c");
        UUID id = seed(file.toString(), "refresh_unpublished", null);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        write(file, "C1,changed", "C2,b");   // C3 lost: 1 of 3 = 33% > 30%; C1 changed
        RunStatus refused = run(id);
        assertThat(refused).isInstanceOf(RunStatus.Failed.class);
        assertThat(((RunStatus.Failed) refused).message()).contains("1 of 3 rows").contains("nothing was removed");
        assertThat(codes("t_refresh_unpublished")).containsExactly("C1=a", "C2=b", "C3=c");
        assertThat(traces(latestRunId(id))).containsExactly(0L, 0L);

        write(file, "C1,changed again", "C2,b");
        RunStatus again = run(id);
        assertThat(again).isInstanceOf(RunStatus.Failed.class);
        assertThat(((RunStatus.Failed) again).message())
            .contains("1 of 3 rows would be removed: the file holds 2 where the table held 3");
        assertThat(codes("t_refresh_unpublished")).containsExactly("C1=a", "C2=b", "C3=c");
    }

    @Test
    void a_table_older_than_the_refresh_publishes_its_rows(@TempDir Path dir) throws Exception {
        // #2268 review: a table created before #1195 has no _seen_run; a publication must not need it.
        Path file = dir.resolve("ref.csv");
        write(file, "C1,a", "C2,b");
        UUID id = seed(file.toString(), "refresh_legacy_rows", null);
        run(id);
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("ALTER TABLE connector.t_refresh_legacy_rows DROP COLUMN _seen_run");
        }

        write(file, "C1,changed", "C2,b");
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(codes("t_refresh_legacy_rows")).containsExactly("C1=changed", "C2=b");
    }

    @Test
    void a_declared_unique_index_takes_a_changed_row(@TempDir Path dir) throws Exception {
        // #2268 review: the old version goes before the new one lands, in the one publication.
        Path file = dir.resolve("ref.csv");
        write(file, "C1,a", "C2,b");
        UUID id = seed(file.toString(), "refresh_unique", null,
            Map.of("indexes", List.of(Map.of("columns", List.of("code"), "unique", true))));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        write(file, "C1,changed", "C2,b");
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(codes("t_refresh_unique")).containsExactly("C1=changed", "C2=b");
    }

    @Inject DynamicTableRegistry registry;

    @Test
    void a_connector_delete_takes_its_stage_too(@TempDir Path dir) throws Exception {
        // #2268 review: a failed run's staged rows never outlive the table, the connector or its tenant.
        Path file = dir.resolve("ref.csv");
        write(file, "C1,a");
        UUID id = seed(file.toString(), "refresh_stage_gone", null);
        run(id);
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO connector_refresh.t_refresh_stage_gone (tenant_id, _source, _run_id, _row_hash) "
                + "VALUES (1, 'csv:refresh_stage_gone', '" + latestRunId(id) + "', 'leftover')");
        }

        TenantContext.runAsSystem(() -> registry.purgeForConnector(id));

        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT to_regclass('connector_refresh.t_refresh_stage_gone') IS NULL")) {
            rs.next();
            assertThat(rs.getBoolean(1)).isTrue();
        }
    }

    @Test
    void a_connector_deleted_and_applied_again_runs_on_its_first_try(@TempDir Path dir) throws Exception {
        // #2413: the delete dropped the stage, the stage cache still held it, the next first run wrote into nothing.
        Path file = dir.resolve("ref.csv");
        write(file, "C1,a", "C2,b");
        String table = "refresh_reapplied_" + Long.toHexString(System.nanoTime());
        UUID id = seed(file.toString(), table, null);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        TenantContext.runAsSystem(() -> registry.purgeForConnector(id));

        UUID again = seed(file.toString(), table, null);
        assertThat(run(again)).isInstanceOf(RunStatus.Completed.class);
        assertThat(codes("t_" + table)).containsExactly("C1=a", "C2=b");
    }

    @Test
    void the_stage_is_crash_safe(@TempDir Path dir) throws Exception {
        // Crash recovery empties an UNLOGGED table: a run that outlives a database restart would publish half a file.
        Path file = dir.resolve("ref.csv");
        write(file, "C1,a");
        run(seed(file.toString(), "refresh_logged", null));
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT relpersistence FROM pg_class "
                 + "WHERE oid = to_regclass('connector_refresh.t_refresh_logged')")) {
            rs.next();
            assertThat(rs.getString(1)).isEqualTo("p");
        }
    }

    @Test
    void an_accepted_run_publishes_its_changes_and_records_them(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, rows(10).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_published", null);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        List<String> next = new ArrayList<>(rows(10).subList(0, 9));
        next.set(0, "C00,w");
        write(file, next.toArray(String[]::new));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(codes("t_refresh_published")).hasSize(9).contains("C00=w").doesNotContain("C00=v", "C09=v");
        assertThat(removed(id)).isEqualTo(1);
        assertThat(traces(latestRunId(id))[0]).isEqualTo(1L);   // one ledger row for the table: written 1, removed 2
    }

    @Test
    void an_empty_file_fails_the_run_and_keeps_the_table(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, rows(5).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_empty", null);
        run(id);

        write(file);
        RunStatus second = run(id);
        assertThat(second).isInstanceOf(RunStatus.Failed.class);
        assertThat(((RunStatus.Failed) second).message()).contains("empty").contains("nothing was removed");
        assertThat(codes("t_refresh_empty")).hasSize(5);
    }

    @Test
    void an_empty_file_on_a_table_older_than_the_refresh_is_refused_not_an_sql_error(@TempDir Path dir) throws Exception {
        // #1214 review: a table created before #1195 gets _seen_run from the first chunk that writes a
        // row; an empty first refresh writes none, and the guard must still speak — not the database.
        Path file = dir.resolve("ref.csv");
        write(file, rows(5).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_legacy_empty", null);
        run(id);
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("ALTER TABLE connector.t_refresh_legacy_empty DROP COLUMN _seen_run");
        }

        write(file);
        RunStatus second = run(id);

        assertThat(second).isInstanceOf(RunStatus.Failed.class);
        assertThat(((RunStatus.Failed) second).message()).contains("empty").doesNotContain("does not exist");
        assertThat(codes("t_refresh_legacy_empty")).hasSize(5);
    }

    @Test
    void a_drop_beyond_the_default_threshold_fails_and_removes_nothing_until_raised(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, rows(10).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_threshold", null);
        run(id);

        write(file, rows(10).subList(0, 6).toArray(String[]::new));   // 4 of 10 = 40% > 30%
        RunStatus refused = run(id);
        assertThat(refused).isInstanceOf(RunStatus.Failed.class);
        assertThat(((RunStatus.Failed) refused).message())
            .contains("4 of 10 rows").contains("30%").contains("nothing was removed");
        assertThat(codes("t_refresh_threshold")).hasSize(10);

        // The integrator raises the threshold and runs again: the same, unchanged file is re-read
        // in full — a refused run must not leave a position that skips it.
        configure(id, c -> c.put("refresh", Map.of("max_removed", "50%")));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(codes("t_refresh_threshold")).hasSize(6);
    }

    @Test
    void the_threshold_can_be_switched_off(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, rows(10).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_off", Map.of("max_removed", "off"));
        run(id);
        write(file, "C00,v");
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(codes("t_refresh_off")).containsExactly("C00=v");
    }

    @Test
    void an_unchanged_file_is_not_re_read_and_removes_nothing(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, rows(5).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_unchanged", null);
        run(id);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(codes("t_refresh_unchanged")).hasSize(5);
    }

    @Test
    void a_drop_folder_never_removes_rows(@TempDir Path dir) throws Exception {
        write(dir.resolve("2026-01-01.csv"), rows(5).toArray(String[]::new));
        UUID id = seed(dir.resolve("*.csv").toString(), "refresh_glob", null);
        run(id);
        write(dir.resolve("2026-01-02.csv"), "Z,new");
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(codes("t_refresh_glob")).hasSize(6);
    }

    // ── #2716: a run stopped mid-file (a failing chunk, a cancel, a hub that dies: the same stored state) ───

    /** Stops the run on the row holding {@code n/a}, in the file's second chunk: the first one is stored. */
    private static final Map<String, Object> STOPS_ON_NA = Map.of("mapping", Map.of("on-error", Map.of("default", "fail"),
        "cell", List.of(Map.of("parse-number", Map.of("column", "stock", "decimal-separator", ".")))));

    /** The same mapping, the row holding {@code n/a} landing with an empty stock. */
    private static final Map<String, Object> LANDS_NA = Map.of("mapping", Map.of("cell",
        List.of(Map.of("parse-number", Map.of("column", "stock", "decimal-separator", ".")))));

    /** {@code n} rows holding {@code label}, more than one chunk of them; the row {@code stopAt} holds n/a. */
    private static String[] many(int n, String label, int stopAt) {
        String[] out = new String[n];
        for (int i = 0; i < n; i++) out[i] = String.format("R%04d,%s,%s", i, label, i == stopAt ? "n/a" : "1");
        return out;
    }

    private static void writeStock(Path file, String... rows) throws Exception {
        Files.writeString(file, "code,label,stock\n" + String.join("\n", rows) + "\n");
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(++stamp)));
    }

    /** The table's rows per label. */
    private Map<String, Long> labels(String table) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT label, count(*) FROM connector." + table
                 + " WHERE tenant_id = 1 GROUP BY label")) {
            Map<String, Long> out = new HashMap<>();
            while (rs.next()) out.put(rs.getString(1), rs.getLong(2));
            return out;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void configure(UUID id, Consumer<Map<String, Object>> change) {
        TenantContext.runAsSystem(() -> {
            try {
                utx.begin();
                Connector c = connectors.findById(id);
                Map<String, Object> config = new HashMap<>(c.getConfig());
                change.accept(config);
                c.setConfig(config);
                utx.commit();
            } catch (Exception e) {
                try { utx.rollback(); } catch (Exception _) { /* no transaction to roll back */ }
                throw new RuntimeException(e);
            }
        });
    }

    /** A table holding 1,200 rows « old », then a run over the same codes, now « new », stopped in its second chunk. */
    private UUID stoppedMidFile(Path file, String table) throws Exception {
        writeStock(file, many(1200, "old", -1));
        UUID id = seed(file.toString(), table, null, Map.of());
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        configure(id, c -> c.putAll(STOPS_ON_NA));
        writeStock(file, many(1200, "new", 700));
        assertThat(run(id)).isInstanceOf(RunStatus.Failed.class);
        assertThat(latestRun(id)[0]).as("stopped in the second chunk, the first one stored").isEqualTo(500);
        assertThat(labels("t_" + table)).as("a stopped run publishes nothing").isEqualTo(Map.of("old", 1200L));
        configure(id, c -> c.remove("mapping"));
        return id;
    }

    private long staged(String table) {
        return scalar(adminDs, "SELECT count(*) FROM connector_refresh.t_" + table);
    }

    @Test
    void the_run_after_a_stopped_one_replaces_the_table_and_never_doubles_it(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        UUID id = stoppedMidFile(file, "refresh_stopped");

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(latestRun(id)[0]).as("read from its first row").isEqualTo(1200);
        assertThat(labels("t_refresh_stopped")).isEqualTo(Map.of("new", 1200L));
        assertThat(staged("refresh_stopped")).isZero();
    }

    @Test
    void a_file_replaced_after_a_stopped_run_is_read_from_its_first_row(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        UUID id = stoppedMidFile(file, "refresh_stopped_replaced");
        writeStock(file, many(1100, "newer", -1));   // today's export, 100 rows gone at the source

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(labels("t_refresh_stopped_replaced")).isEqualTo(Map.of("newer", 1100L));
        assertThat(removed(id)).isEqualTo(100);
    }

    @Test
    void the_guard_judges_the_run_after_a_stopped_one(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        UUID id = stoppedMidFile(file, "refresh_stopped_guard");
        writeStock(file, many(600, "cut", -1));   // half the rows: a truncated export

        assertThat(run(id)).isInstanceOf(RunStatus.Failed.class);

        assertThat(labels("t_refresh_stopped_guard")).isEqualTo(Map.of("old", 1200L));
    }

    /** #2756 review: the file is gone before the next run. Nothing was read again: the run says so, and never succeeds. */
    @Test
    void a_file_gone_after_a_stopped_run_fails_the_run_until_it_is_back(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        UUID id = stoppedMidFile(file, "refresh_stopped_gone");
        Path away = Files.move(file, dir.resolve("away.csv"));

        RunStatus gone = run(id);

        assertThat(gone).isInstanceOf(RunStatus.Failed.class);
        assertThat(((RunStatus.Failed) gone).message()).contains("ref.csv is gone").contains("reset-cursor");
        assertThat(labels("t_refresh_stopped_gone")).isEqualTo(Map.of("old", 1200L));

        Files.move(away, file);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(labels("t_refresh_stopped_gone")).isEqualTo(Map.of("new", 1200L));
    }

    /**
     * #2892: refused, then taken away. The next run found no file and no position: Completed, IN 0, and the figure the
     * refused file contradicts was attested again. Every run fails until the file is back; an empty one is refused too.
     */
    @Test
    void a_refused_file_taken_away_fails_the_run_until_it_is_back(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, "C1,a", "C2,b", "C3,c", "C4,d");
        UUID id = seed(file.toString(), "refresh_refused_gone", null);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        for (String[] cut : new String[][] {{"C1,a"}, {}}) {
            write(file, cut);
            assertThat(run(id)).as("%d rows left", cut.length).isInstanceOf(RunStatus.Failed.class);
            Path away = Files.move(file, dir.resolve("away.csv"));

            for (int night = 0; night < 2; night++) {
                RunStatus gone = run(id);
                assertThat(gone).isInstanceOf(RunStatus.Failed.class);
                assertThat(((RunStatus.Failed) gone).message()).contains("ref.csv is gone, and the last run did not publish it")
                    .contains("reset-cursor");
            }
            Files.move(away, file);
        }
        write(file, "C1,a", "C2,b", "C3,c", "C4,e");
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(codes("t_refresh_refused_gone")).containsExactly("C1=a", "C2=b", "C3=c", "C4=e");

        Files.delete(file);
        assertThat(run(id)).as("published, then gone: nothing is owed").isInstanceOf(RunStatus.Completed.class);
    }

    /** #2892: refused, then published with its header alone: gone after that, no file is waited for. */
    @Test
    void a_refused_file_published_without_a_row_is_not_waited_for(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, "C1,a", "C2,b", "C3,c", "C4,d");
        UUID id = seed(file.toString(), "refresh_refused_header", null);
        run(id);
        write(file);
        assertThat(run(id)).isInstanceOf(RunStatus.Failed.class);
        execSql(adminDs, "DELETE FROM connector.t_refresh_refused_header");   // nothing left to shrink: the guard lets it pass
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        Files.delete(file);

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
    }

    /** A refusal leaves a position mid-file too, once the file is longer than a chunk: the next run reads it whole. */
    @Test
    void a_refused_file_longer_than_a_chunk_is_read_whole_again(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        writeStock(file, many(1200, "old", -1));
        UUID id = seed(file.toString(), "refresh_refused_long", null);
        run(id);
        writeStock(file, many(700, "new", -1));
        assertThat(run(id)).isInstanceOf(RunStatus.Failed.class);
        configure(id, c -> c.put("refresh", Map.of("max_removed", "off")));

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(labels("t_refresh_refused_long")).isEqualTo(Map.of("new", 700L));
    }

    /** Runs that stop one after the other do not pile their rows up in the stage. */
    @Test
    void stopped_runs_do_not_pile_up_in_the_stage(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        UUID id = stoppedMidFile(file, "refresh_stopped_twice");
        long once = staged("refresh_stopped_twice");
        configure(id, c -> c.putAll(STOPS_ON_NA));

        assertThat(run(id)).isInstanceOf(RunStatus.Failed.class);
        assertThat(run(id)).isInstanceOf(RunStatus.Failed.class);

        assertThat(once).isEqualTo(500);
        assertThat(staged("refresh_stopped_twice")).isEqualTo(once);
    }

    /** What the upgrade note tells: a table an earlier release doubled is repaired by a read from the start. */
    @Test
    void a_table_doubled_by_an_earlier_release_is_repaired(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, rows(10).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_doubled", null);
        run(id);
        execSql(adminDs, "INSERT INTO connector.t_refresh_doubled (tenant_id, _source, _row_hash, _run_id, code, label) "
            + "SELECT tenant_id, _source, 'x' || _row_hash, _run_id, code, 'before' FROM connector.t_refresh_doubled");
        execSql(adminDs, "DELETE FROM connector.connector_cursor WHERE endpoint_id IN (SELECT id FROM connector.connector_endpoint "
            + "WHERE connector_id = '" + id + "')");

        assertThat(run(id)).as("half the rows would go: the guard speaks").isInstanceOf(RunStatus.Failed.class);
        configure(id, c -> c.put("refresh", Map.of("max_removed", "off")));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(labels("t_refresh_doubled")).isEqualTo(Map.of("v", 10L));
    }

    // ── #2830: the count of a refresh ─────────────────────────────────────────────────────────

    /** Without statistics PostgreSQL takes both tables for empty, and joins them row by row: minutes on 20,000 rows. */
    @Test
    void a_refresh_is_counted_on_tables_that_have_statistics(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, rows(50).toArray(String[]::new));
        UUID id = seed(file.toString(), "refresh_analysed", null);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        write(file, rows(49).toArray(String[]::new));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        for (String schema : List.of("connector", "connector_refresh")) {
            assertThat(scalar(adminDs, "SELECT count(DISTINCT tablename) FROM pg_stats WHERE schemaname = '" + schema
                + "' AND tablename = 't_refresh_analysed'")).as(schema).isEqualTo(1);
        }
    }

    /** An index built beside the readers holds the table for minutes: the refresh is counted and published meanwhile. */
    @Test
    void a_refresh_does_not_wait_for_an_index_built_on_its_table(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, "A,old");
        UUID id = seed(file.toString(), "refresh_beside_index", null);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        write(file, "A,new");

        Jdbc.transaction(adminDs, "beside", held -> {
            // what CREATE INDEX CONCURRENTLY holds
            Jdbc.update(held, "beside", "LOCK TABLE connector.t_refresh_beside_index IN SHARE UPDATE EXCLUSIVE MODE", ps -> { });
            assertThat(engine.submitAsync(id, new RunTrigger.Manual(1L)).get(30, TimeUnit.SECONDS)).isInstanceOf(RunStatus.Completed.class);
        });

        assertThat(codes("t_refresh_beside_index")).containsExactly("A=new");
    }

    /**
     * The count, then the publication, wait on a lock another session holds, as they would on a long query: a cancel ends
     * the run there.
     */
    @ParameterizedTest
    @ValueSource(strings = {"LOCK TABLE connector_refresh.%s IN SHARE UPDATE EXCLUSIVE MODE",
        "UPDATE connector.%s SET label = label"})
    void a_cancel_stops_the_refresh_and_publishes_nothing(String obstacle, @TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, "A,old");
        String name = "refresh_cancelled_" + (obstacle.startsWith("LOCK") ? "count" : "publish");
        UUID id = seed(file.toString(), name, null);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        write(file, "A,new");

        try (Connection held = adminDs.getConnection()) {
            held.setAutoCommit(false);
            try {
                Jdbc.update(held, "obstacle", obstacle.formatted("t_" + name), ps -> { });
                Future<RunStatus> run = engine.submitAsync(id, new RunTrigger.Manual(1L));
                int waiting = LockWaits.awaitBlockedBy(adminDs, held);
                UUID live = Jdbc.queryOne(adminDs, "live", "SELECT id FROM connector.connector_run WHERE connector_id = ? AND status"
                    + " = 'Running'", ps -> ps.setObject(1, id), rs -> rs.getObject(1, UUID.class)).orElseThrow();

                assertThat(engine.cancel(live)).isTrue();

                assertThat(run.get(10, TimeUnit.SECONDS)).isInstanceOf(RunStatus.Cancelled.class);
                assertThat(scalar(adminDs, "SELECT count(*) FROM pg_locks WHERE NOT granted AND pid = " + waiting))
                    .as("the query itself is over").isZero();
            } finally {
                held.rollback();
                held.setAutoCommit(true);
            }
        }
        assertThat(codes("t_" + name)).containsExactly("A=old");
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(codes("t_" + name)).as("the next run publishes what the cancelled one had read").containsExactly("A=new");
    }

    /**
     * The last moment a cancel is in time is the publication's COMMIT, held here by a deferred trigger: undone by the cancel,
     * the run ends Cancelled and published nothing; gone through in spite of it, the rows are there and the run says so.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void a_cancel_that_meets_the_commit_leaves_the_status_of_what_the_commit_did(boolean undone, @TempDir Path dir) throws Exception {
        Path file = dir.resolve("ref.csv");
        write(file, "A,old");
        String name = "refresh_commit_" + (undone ? "undone" : "done");
        UUID id = seed(file.toString(), name, null);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        write(file, "A,new");
        String waits = "PERFORM pg_advisory_xact_lock(hashtextextended('" + name + "', 0));";
        execSql(adminDs, "CREATE FUNCTION connector." + name + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
            + (undone ? waits : "BEGIN " + waits + " EXCEPTION WHEN query_canceled THEN NULL; END;") + " RETURN NULL; END $$");
        execSql(adminDs, "CREATE CONSTRAINT TRIGGER " + name + " AFTER INSERT ON connector.t_" + name
            + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION connector." + name + "()");
        try (Connection held = adminDs.getConnection()) {
            held.setAutoCommit(false);
            try {
                Jdbc.queryOne(held, "obstacle", "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", ps -> ps.setString(1, name), rs -> 1);
                Future<RunStatus> run = engine.submitAsync(id, new RunTrigger.Manual(1L));
                int waiting = LockWaits.awaitBlockedBy(adminDs, held);
                assertThat(Jdbc.queryOne(adminDs, "statement", "SELECT query FROM pg_stat_activity WHERE pid = ?",
                    ps -> ps.setInt(1, waiting), rs -> rs.getString(1))).contains("COMMIT");
                UUID live = Jdbc.queryOne(adminDs, "live", "SELECT id FROM connector.connector_run WHERE connector_id = ? AND status"
                    + " = 'Running'", ps -> ps.setObject(1, id), rs -> rs.getObject(1, UUID.class)).orElseThrow();

                assertThat(engine.cancel(live)).isTrue();

                assertThat(run.get(10, TimeUnit.SECONDS)).isInstanceOf(undone ? RunStatus.Cancelled.class : RunStatus.Completed.class);
            } finally {
                held.rollback();
                held.setAutoCommit(true);
            }
        } finally {
            execSql(adminDs, "DROP FUNCTION connector." + name + "() CASCADE");
        }
        assertThat(codes("t_" + name)).containsExactly(undone ? "A=old" : "A=new");
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(codes("t_" + name)).containsExactly("A=new");
    }

    /** A drop folder: the file a stopped run half read was replaced, and is read from its first row. */
    @Test
    void a_drop_folders_file_replaced_after_a_stopped_run_is_read_from_its_first_row(@TempDir Path dir)
        throws Exception {
        Path file = dir.resolve("g-1.csv");
        writeStock(file, many(1200, "half", 700));
        UUID id = seed(dir.resolve("g-*.csv").toString(), "refresh_glob_stopped", null, STOPS_ON_NA);
        assertThat(run(id)).isInstanceOf(RunStatus.Failed.class);
        configure(id, c -> c.putAll(LANDS_NA));
        writeStock(file, many(1300, "today", -1));

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(labels("t_refresh_glob_stopped")).containsEntry("today", 1300L);
    }

    /** The same file, unchanged: the drop folder goes on where the stopped run was. */
    @Test
    void a_drop_folders_unchanged_file_resumes_where_the_stopped_run_was(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("g-1.csv");
        writeStock(file, many(1200, "same", 700));
        UUID id = seed(dir.resolve("g-*.csv").toString(), "refresh_glob_resumed", null, STOPS_ON_NA);
        assertThat(run(id)).isInstanceOf(RunStatus.Failed.class);
        configure(id, c -> c.putAll(LANDS_NA));

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(latestRun(id)[0]).isEqualTo(700);
        assertThat(labels("t_refresh_glob_resumed")).isEqualTo(Map.of("same", 1200L));
    }

    // ── #2442: what a run leaves its stream's content as, which Lux reads ─────────────────────

    private static final Map<String, Object> DECLARED =
        Map.of("parser", Map.of("has_header", true, "encoding", "IBM850"));

    /** A DOS export: its encoding can only be guessed, and wrong (#1885). */
    private static void writeDos(Path file) throws Exception {
        Files.write(file, "code,label\nC01,Huré\nC02,Perceuse à colonne\n".getBytes(Charset.forName("IBM850")));
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(++stamp)));
    }

    @Test
    void a_run_that_guessed_its_files_encoding_leaves_its_content_guessed(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("dos.csv");
        writeDos(file);
        UUID id = seed(file.toString(), "enc_guessed", null);

        assertThat(run(id)).isInstanceOf(RunStatus.Partial.class);

        assertThat(contentEncoding(id)).isEqualTo("guessed");
    }

    /** Read again from its first row and published whole, under a declared encoding: the doubt is gone. */
    @Test
    void a_whole_read_under_a_declared_encoding_leaves_its_content_declared(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("dos.csv");
        writeDos(file);
        UUID id = seed(file.toString(), "enc_declared", null, DECLARED);

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(contentEncoding(id)).isEqualTo("declared");

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(contentEncoding(id)).as("a run that found the file unchanged read nothing: it says nothing")
            .isNull();
    }

    /** A drop folder only adds: no read of it replaces rows read under a guess. */
    @Test
    void a_drop_folder_never_leaves_its_content_declared(@TempDir Path dir) throws Exception {
        writeDos(dir.resolve("a.csv"));
        UUID id = seed(dir.resolve("*.csv").toString(), "enc_glob", null, DECLARED);

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(contentEncoding(id)).isNull();
    }

    // ── #2470: whether a run left cells of its stream emptied, which Lux reads ────────────────

    /** {@code label} read as an amount: a value that does not read as one is emptied, the row still written. */
    private static final Map<String, Object> AMOUNT = Map.of("mapping",
        Map.of("cell", List.of(Map.of("parse-number", Map.of("column", "label", "decimal-separator", ".")))));

    @Test
    void a_run_that_emptied_a_cell_leaves_its_content_lost_until_read_again_whole(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("amounts.csv");
        write(file, "C01,4200.00", "C02,4200.OO");
        UUID id = seed(file.toString(), "cells_lost", null, AMOUNT);

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(contentCells(id)).isEqualTo("lost");

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(contentCells(id)).as("a run that found the file unchanged read nothing: it says nothing").isNull();

        write(file, "C01,4200.00", "C02,4200.10");
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(contentCells(id)).as("read again whole from its first row, no cell emptied").isEqualTo("whole");
    }

    /**
     * #2897: two exports in a row with a cell that does not read. The last one replaced every row of the first, so it owes
     * alone, and accepting it is enough. Each run keeps the count of its own cells.
     */
    @Test
    void of_two_exports_that_emptied_a_cell_only_the_last_owes(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("amounts.csv");
        write(file, "C01,4200.00", "C02,4200.OO");
        UUID id = seed(file.toString(), "cells_twice", null, AMOUNT);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        write(file, "C01,4200.0O", "C02,4200.10");
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(cells(id)).containsExactly("null 1", "lost 1");
    }

    /** A run that does not publish replaces nothing: the one before still owes its own. */
    @Test
    void an_export_refused_leaves_the_one_before_owing(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("amounts.csv");
        write(file, "C01,4200.OO", "C02,1", "C03,1", "C04,1", "C05,1");
        UUID id = seed(file.toString(), "cells_refused", null, AMOUNT);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        write(file, "C01,4200.0O");   // four rows of five would go: more than max_removed
        assertThat(run(id)).isInstanceOf(RunStatus.Failed.class);

        assertThat(cells(id)).first().isEqualTo("lost 1");
    }

    /** A drop folder adds: each run keeps what it emptied. */
    @Test
    void a_drop_folder_keeps_the_loss_of_each_run(@TempDir Path dir) throws Exception {
        write(dir.resolve("a.csv"), "C01,4200.OO");
        UUID id = seed(dir.resolve("*.csv").toString(), "cells_folder", null, AMOUNT);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        write(dir.resolve("b.csv"), "C02,4200.OO");
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(cells(id)).containsExactly("lost 1", "lost 1");
    }

    /** {@code "<content_cells> <cell_errors>"} of each of the connector's runs, in order. */
    private List<String> cells(UUID id) {
        return Jdbc.query(adminDs, "cells", "SELECT coalesce(content_cells, 'null') || ' ' || cell_errors FROM "
            + "connector.connector_run WHERE connector_id = ? ORDER BY started_at", ps -> ps.setObject(1, id), rs -> rs.getString(1));
    }

    /** A drop folder only adds: no read of it replaces what an earlier run emptied. */
    @Test
    void a_drop_folder_never_leaves_its_content_whole(@TempDir Path dir) throws Exception {
        write(dir.resolve("a.csv"), "C01,4200.00");
        UUID id = seed(dir.resolve("*.csv").toString(), "cells_glob", null, AMOUNT);

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(contentCells(id)).isNull();
    }

    /** content_cells of the connector's latest run. */
    private String contentCells(UUID id) {
        return latest(id, "content_cells");
    }

    /** content_encoding of the connector's latest run. */
    private String contentEncoding(UUID id) {
        return latest(id, "content_encoding");
    }

    /** {@code column} of the connector's latest run. */
    private String latest(UUID id, String column) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT " + column + " FROM connector.connector_run "
                 + "WHERE connector_id = '" + id + "' ORDER BY ended_at DESC NULLS LAST, started_at DESC LIMIT 1")) {
            rs.next();
            return rs.getString(1);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}

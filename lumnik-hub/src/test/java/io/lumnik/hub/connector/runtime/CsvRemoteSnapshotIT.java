package io.lumnik.hub.connector.runtime;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.repository.ConnectorRunRepository;
import io.lumnik.hub.connector.transport.sftp.SftpTestImage;
import io.lumnik.hub.testsupport.TestSecrets;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2270: one remote file the manifest declares a snapshot is the source's whole state — the ERP's open items,
 * overwritten every morning on its export server. A row the new version no longer holds leaves the table, under the
 * full refresh's guards; without the declaration, the same remote file only ever adds rows.
 */
@QuarkusTest
class CsvRemoteSnapshotIT {

    @Inject TestSecrets testSecrets;
    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject ConnectorRunRepository runs;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    static GenericContainer<?> sftp;
    static final String USER = "erp";
    static final String PASSWORD = "snapshot-it-" + UUID.randomUUID();
    static final String SECRET = "C2270_SFTP_PASSWORD";

    @BeforeAll
    static void start() {
        sftp = SftpTestImage.container(USER + ":" + PASSWORD + ":1001:1001:export");
        sftp.start();
    }

    @AfterAll
    static void stop() {
        if (sftp != null) sftp.stop();
    }

    @BeforeEach
    void holdTheSecret() {
        testSecrets.put(1L, SECRET, PASSWORD);
    }

    private static int minute = 0;

    /** The export job's gesture: the whole file rewritten, with a modification time later than the last one. */
    private static void export(String file, String... rows) throws Exception {
        exportAt(String.format("2026110206%02d.00", ++minute), file, rows);
    }

    /** The file written with the modification time {@code at}, as {@code touch -t} reads it. */
    private static void exportAt(String at, String file, String... rows) throws Exception {
        String body = "code,label\n" + String.join("\n", rows) + "\n";
        var done = sftp.execInContainer("sh", "-c", "printf '%s' \"$1\" > /home/" + USER + "/export/" + file
            + " && touch -t " + at + " /home/" + USER + "/export/" + file + " && chown " + USER + " /home/" + USER
            + "/export/" + file, "sh", body);
        assertThat(done.getExitCode()).as(done.getStderr()).isZero();
    }

    private UUID seed(String table, String file, boolean snapshot) {
        Map<String, Object> transport = Map.of("kind", "sftp", "host", sftp.getHost(), "port", sftp.getMappedPort(22),
            "user", USER, "path", "/export/" + file, "password_env", SECRET, "strict_host_key", false);
        return TenantContext.callAsSystem(() -> {
            try {
                utx.begin();
                var c = new Connector();
                c.setTenantId(1L); c.setName("snapshot-" + System.nanoTime()); c.setTypeId("csv-file");
                Map<String, Object> config = new HashMap<>(Map.of("kind", "csv-file", "transport", transport,
                    "parser", Map.of("has_header", true), "after_process", "none"));
                if (snapshot) config.put("refresh", Map.of("snapshot", true));
                c.setConfig(config);
                connectors.persist(c); connectors.flush();
                var ep = new ConnectorEndpoint();
                ep.setConnectorId(c.getId()); ep.setTenantId(1L); ep.setName("default");
                ep.setMethod("GET"); ep.setPath("/export/" + file); ep.setEnabled(true);
                ep.setConfig(Map.of("name", table));
                endpoints.persist(ep);
                utx.commit();
                return c.getId();
            } catch (Exception e) {
                try { utx.rollback(); } catch (Exception _) { /* nothing to roll back */ }
                throw new RuntimeException(e);
            }
        });
    }

    private RunStatus run(UUID id) {
        return engine.runSync(id, new RunTrigger.Manual(1L));
    }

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

    private static List<String> rows(int n) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(String.format("F%02d,open", i));
        return out;
    }

    /** IN and files unchanged of the connector's latest run: what `lm run get` and a freshness proof say. */
    private List<Long> latestRun(UUID id) {
        ConnectorRun r = TenantContext.callAsSystem(() -> runs.findLatestActiveByConnector(id).orElseThrow());
        return List.of(r.getRecordsIn(), r.getFilesUnchanged());
    }

    @Test
    void the_same_snapshot_found_again_is_said_unchanged() throws Exception {
        // #2360: the server still holds the version last read — the run says so, as for a local file, not "no file"
        export("unchanged.csv", rows(3).toArray(String[]::new));
        UUID id = seed("snapshot_unchanged", "unchanged.csv", true);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(latestRun(id)).containsExactly(3L, 0L);

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(latestRun(id)).containsExactly(0L, 1L);
        assertThat(codes("t_snapshot_unchanged")).hasSize(3);
    }

    @Test
    void a_paid_invoice_leaves_the_table_when_the_remote_file_is_a_snapshot() throws Exception {
        export("open-items.csv", rows(10).toArray(String[]::new));
        UUID id = seed("snapshot_items", "open-items.csv", true);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(codes("t_snapshot_items")).hasSize(10);

        List<String> next = new ArrayList<>(rows(10).subList(1, 10));   // F00 paid
        next.set(0, "F01,reminded");                                     // F01 changed
        export("open-items.csv", next.toArray(String[]::new));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(codes("t_snapshot_items")).hasSize(9).contains("F01=reminded").doesNotContain("F00=open", "F01=open");
    }

    @Test
    void a_truncated_remote_snapshot_is_refused_and_publishes_nothing() throws Exception {
        export("truncated.csv", rows(10).toArray(String[]::new));
        UUID id = seed("snapshot_truncated", "truncated.csv", true);
        run(id);

        export("truncated.csv", rows(10).subList(0, 6).toArray(String[]::new));   // 4 of 10 = 40% > 30%
        RunStatus refused = run(id);

        assertThat(refused).isInstanceOf(RunStatus.Failed.class);
        assertThat(((RunStatus.Failed) refused).message()).contains("4 of 10 rows").contains("nothing was removed");
        assertThat(codes("t_snapshot_truncated")).hasSize(10);
    }

    @Test
    void a_snapshot_overwritten_with_zero_bytes_is_refused_and_keeps_the_accepted_rows() throws Exception {
        // #2275 review: the sftp listing skips a zero-byte file; a declared snapshot is still the one file it names, so
        // an empty export reaches the empty-file guard instead of reading as "no export came".
        export("emptied.csv", rows(5).toArray(String[]::new));
        UUID id = seed("snapshot_emptied", "emptied.csv", true);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        String at = String.format("2026110206%02d.00", ++minute);
        var done = sftp.execInContainer("sh", "-c", ": > /home/" + USER + "/export/emptied.csv && touch -t " + at
            + " /home/" + USER + "/export/emptied.csv");
        assertThat(done.getExitCode()).as(done.getStderr()).isZero();
        RunStatus refused = run(id);

        assertThat(refused).isInstanceOf(RunStatus.Failed.class);
        assertThat(((RunStatus.Failed) refused).message()).contains("empty").contains("nothing was removed");
        assertThat(codes("t_snapshot_emptied")).hasSize(5);
    }

    /** {@code n} rows labelled {@code label}, more than one chunk of them; the row {@code stopAt} holds n/a. */
    private static String[] many(int n, String label, int stopAt) {
        String[] out = new String[n];
        for (int i = 0; i < n; i++) out[i] = String.format("R%04d,%s", i, i == stopAt ? "n/a" : label);
        return out;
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
                try { utx.rollback(); } catch (Exception _) { /* nothing to roll back */ }
                throw new RuntimeException(e);
            }
        });
    }

    /** #2756 review: stopped in the second chunk, then an older export put back, longer than a chunk: read to its end. */
    @Test
    void an_older_snapshot_put_back_after_a_stopped_run_replaces_the_table() throws Exception {
        export("older.csv", many(1200, "1", -1));
        UUID id = seed("snapshot_older", "older.csv", true);
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        configure(id, c -> c.put("mapping", Map.of("on-error", Map.of("default", "fail"),
            "cell", List.of(Map.of("parse-number", Map.of("column", "label", "decimal-separator", "."))))));
        export("older.csv", many(1200, "2", 700));
        assertThat(run(id)).isInstanceOf(RunStatus.Failed.class);
        assertThat(latestRun(id).getFirst()).as("stopped in the second chunk").isEqualTo(500L);
        configure(id, c -> c.remove("mapping"));
        exportAt("202611010600.00", "older.csv", many(1200, "3", -1));

        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);

        assertThat(latestRun(id)).containsExactly(1200L, 0L);
        assertThat(codes("t_snapshot_older")).hasSize(1200).allMatch(code -> code.endsWith("=3"));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(latestRun(id)).as("then unchanged").containsExactly(0L, 1L);
    }

    @Test
    void without_the_declaration_a_remote_file_only_adds() throws Exception {
        export("drop.csv", rows(3).toArray(String[]::new));
        UUID id = seed("snapshot_undeclared", "drop.csv", false);
        run(id);

        export("drop.csv", rows(3).subList(0, 2).toArray(String[]::new));
        assertThat(run(id)).isInstanceOf(RunStatus.Completed.class);
        assertThat(codes("t_snapshot_undeclared")).hasSize(3);
    }
}

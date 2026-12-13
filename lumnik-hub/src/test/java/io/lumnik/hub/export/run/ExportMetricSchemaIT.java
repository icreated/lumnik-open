package io.lumnik.hub.export.run;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V113 (#2242): what the database itself refuses about an Export of a metric. A handled metric run carries the address
 * it reached and the result it read, or the unique index "one result handled once per address" would protect nothing
 * (PostgreSQL lets NULLs repeat); an entity run carries none of them; a metric delivery carries no document.
 */
@QuarkusTest
class ExportMetricSchemaIT {

    static final long TENANT = 1L;
    static final String SHA = "'" + "ab".repeat(32) + "'";
    static final String ADDRESS = "'" + "cd".repeat(32) + "'";

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** A valid run row, as SQL literals by column; a case overrides some (null removes the column: SQL NULL). */
    static Map<String, String> run(String export, String status) {
        Map<String, String> r = new LinkedHashMap<>();
        r.put("tenant_id", "1");
        r.put("export_id", "md5('" + export + "')::uuid");   // one id per name: what decides "handled" is an Export's
        r.put("export_name", "'" + export + "'");
        r.put("scope", "'purchasing'");
        r.put("destination_kind", "'sftp'");
        r.put("manifest_sha256", SHA);
        r.put("trigger", "'metric'");
        r.put("metric", "'coverage'");
        r.put("destination_sha256", ADDRESS);
        r.put("artifact_time", "now()");
        r.put("attempt", "1");
        r.put("status", "'" + status + "'");
        r.put("started_at", "now()");
        switch (status) {
            case "Running" -> { }
            case "Completed" -> {
                r.put("ended_at", "now()");
                r.put("generation", "741");
                r.put("row_count", "3");
                r.put("byte_count", "42");
                r.put("sha256", SHA);
                r.put("location", "'/inbound/coverage-741.csv'");
            }
            case "Unchanged" -> {
                r.put("ended_at", "now()");
                r.put("generation", "748");
                r.put("row_count", "3");
                r.put("byte_count", "42");
                r.put("sha256", SHA);
                r.put("same_as_run_id", "(SELECT id FROM connector.export_run WHERE export_name = 'schema-anchor' LIMIT 1)");
            }
            default -> throw new IllegalArgumentException(status);
        }
        return r;
    }

    static Map<String, String> with(Map<String, String> row, String... columnValue) {
        Map<String, String> r = new LinkedHashMap<>(row);
        for (int i = 0; i < columnValue.length; i += 2) r.put(columnValue[i], columnValue[i + 1]);
        return r;
    }

    static Map<String, String> entity(String status) {
        Map<String, String> r = with(run("schema-entity", status), "trigger", "'manual'", "metric", null,
            "destination_sha256", null, "generation", null, "same_as_run_id", null, "entity_name", "'Customer'");
        return r;
    }

    void insert(Map<String, String> row) {
        Map<String, String> present = new LinkedHashMap<>();
        row.forEach((k, v) -> { if (v != null) present.put(k, v); });
        Jdbc.update(adminDs, "ExportMetricSchemaIT.insert", "INSERT INTO connector.export_run ("
            + String.join(", ", present.keySet()) + ") VALUES (" + String.join(", ", present.values()) + ")", ps -> {});
    }

    void anchor() {
        Jdbc.update(adminDs, "ExportMetricSchemaIT.clean", "DELETE FROM connector.export_run WHERE export_name LIKE 'schema-%' "
            + "AND export_name <> 'schema-anchor'", ps -> {});
        boolean present = Jdbc.queryOne(adminDs, "ExportMetricSchemaIT.anchor?", "SELECT EXISTS (SELECT 1 FROM "
            + "connector.export_run WHERE export_name = 'schema-anchor')", ps -> {}, rs -> rs.getBoolean(1)).orElseThrow();
        if (!present) insert(run("schema-anchor", "Completed"));
    }

    static Stream<Map<String, String>> invalidRuns() {
        return Stream.of(
            with(run("schema-a", "Completed"), "generation", null),
            with(run("schema-a2", "Completed"), "destination_sha256", null),
            with(run("schema-b", "Running"), "destination_sha256", null),
            with(run("schema-c", "Unchanged"), "destination_sha256", null),
            with(run("schema-d", "Unchanged"), "generation", null),
            with(run("schema-e", "Unchanged"), "same_as_run_id", null),
            with(run("schema-f", "Unchanged"), "sha256", null),
            with(run("schema-g", "Unchanged"), "row_count", null),
            with(run("schema-h", "Unchanged"), "byte_count", null),
            with(run("schema-i", "Unchanged"), "location", "'/inbound/x.csv'"),
            with(run("schema-j", "Unchanged"), "failure_code", "'publication'", "failure_reason", "'down'"),
            with(entity("Unchanged"), "same_as_run_id",
                "(SELECT id FROM connector.export_run WHERE export_name = 'schema-anchor' LIMIT 1)",
                "generation", "748", "destination_sha256", ADDRESS),
            with(entity("Completed"), "generation", "741"),
            with(entity("Running"), "destination_sha256", ADDRESS),
            with(entity("Running"), "same_as_run_id",
                "(SELECT id FROM connector.export_run WHERE export_name = 'schema-anchor' LIMIT 1)"),
            with(run("schema-k", "Running"), "metric", null),
            with(run("schema-l", "Running"), "trigger", "'manual'"),
            with(run("schema-m", "Running"), "metric", null, "entity_name", null),
            with(run("schema-n", "Running"), "entity_name", "'Customer'"));
    }

    @ParameterizedTest
    @MethodSource("invalidRuns")
    void invalidMetricRowsRefused(Map<String, String> row) {
        anchor();
        assertThatThrownBy(() -> insert(row)).rootCause().hasMessageContaining("violates check constraint");
    }

    @Test
    void validMetricRowsInsert() {
        anchor();
        insert(run("schema-ok-running", "Running"));
        insert(run("schema-ok-completed", "Completed"));
        insert(run("schema-ok-unchanged", "Unchanged"));
        insert(entity("Completed"));
        // a run failed before any address (its Export gone) is still a metric run
        insert(with(run("schema-ok-failed", "Running"), "status", "'Failed'", "ended_at", "now()",
            "failure_code", "'definition'", "failure_reason", "'gone'", "destination_sha256", null));
    }

    @Test
    void oneGenerationHandledOncePerAddress() {
        anchor();
        insert(run("schema-handled", "Completed"));
        assertThatThrownBy(() -> insert(with(run("schema-handled", "Unchanged"), "generation", "741")))
            .rootCause().hasMessageContaining("uq_export_run_generation_handled");
        insert(with(run("schema-handled", "Completed"), "destination_sha256", "'" + "ef".repeat(32) + "'"));
    }

    void obligation(String export, String metric, String docKey, String status, String runId) {
        Jdbc.update(adminDs, "ExportMetricSchemaIT.obligation", "INSERT INTO connector.export_obligation (tenant_id, "
            + "export_name, event_xact, metric, doc_key, entry_seq, observed_at, workflow, entry, entity_name, scope, "
            + "status, run_id, export_id) VALUES (1, ?, 1, ?, ?, ?, ?, ?, ?, ?, 'purchasing', ?, ?::uuid, md5(?)::uuid)",
            ps -> {
                boolean entry = docKey != null;
                ps.setString(1, export);
                ps.setString(2, metric);
                ps.setString(3, docKey);
                ps.setObject(4, entry ? 1L : null);
                ps.setObject(5, entry ? OffsetDateTime.now() : null);
                ps.setString(6, entry ? "loading" : null);
                ps.setString(7, entry ? "ready" : null);
                ps.setString(8, entry ? "Parcel" : null);
                ps.setString(9, status);
                ps.setString(10, runId);
                ps.setString(11, export);
            });
    }

    @Test
    void aMetricDeliveryCarriesNoDocumentAndOneWaitsPerExport() {
        String export = "schema-deliv-" + UUID.randomUUID();
        obligation(export, "coverage", null, "Pending", null);
        assertThatThrownBy(() -> obligation(export, "coverage", null, "Pending", null))
            .rootCause().hasMessageContaining("uq_export_obligation_metric_pending");
        assertThatThrownBy(() -> obligation(export + "-x", "coverage", "LD-1", "Pending", null))
            .rootCause().hasMessageContaining("violates check constraint");
        assertThatThrownBy(() -> obligation(export + "-y", null, null, "Pending", null))
            .rootCause().hasMessageContaining("violates check constraint");
        anchor();
        UUID anchorRun = Jdbc.queryOne(adminDs, "anchorRun", "SELECT id FROM connector.export_run "
            + "WHERE export_name = 'schema-anchor' LIMIT 1", ps -> {}, rs -> rs.getObject(1, UUID.class)).orElseThrow();
        obligation(export + "-closed", "coverage", null, "Closed", anchorRun.toString());
        assertThatThrownBy(() -> obligation(export + "-closed2", "coverage", null, "Closed", null))
            .rootCause().hasMessageContaining("violates check constraint");
    }
    // ── V114 (#2243): an Export subscribed to a metric's publication ───────────────────────────────────────────────

    /** Inserts a metric Export's manifest row with these subscription columns (SQL literals); none is ever kept. */
    void manifest(String onMetric, String onXact, String onWorkflow, String onEntry) {
        Jdbc.update(adminDs, "ExportMetricSchemaIT.manifest", "INSERT INTO connector.export_manifest (tenant_id, name, "
            + "scope, source_metric, destination_kind, yaml_text, on_metric, on_xact, on_workflow, on_entry) VALUES (1, "
            + "'schema-on-' || gen_random_uuid(), 'purchasing', 'coverage', 'sftp', 'x', " + onMetric + ", " + onXact
            + ", " + onWorkflow + ", " + onEntry + ")", ps -> {});
    }

    @Test
    void onMetricMustBeTheSourceMetric() {
        assertThatThrownBy(() -> manifest("'other'", "1", "NULL", "NULL"))
            .rootCause().hasMessageContaining("export_manifest_on_metric_source_check");
    }

    /** NULL = 'coverage' is UNKNOWN, which a CHECK lets through: an entity's Export must still not subscribe to a metric. */
    @Test
    void anEntityExportCannotSubscribeToAMetric() {
        assertThatThrownBy(() -> Jdbc.update(adminDs, "ExportMetricSchemaIT.entityOnMetric", "INSERT INTO "
                + "connector.export_manifest (tenant_id, name, scope, entity_name, source_metric, destination_kind, "
                + "yaml_text, on_metric, on_xact) VALUES (1, 'schema-on-' || gen_random_uuid(), 'purchasing', "
                + "'ExpStock2242', NULL, 'sftp', 'x', 'coverage', 1)", ps -> {}))
            .rootCause().hasMessageContaining("export_manifest_on_metric_source_check");
    }

    @Test
    void onMetricNeedsItsBoundary() {
        assertThatThrownBy(() -> manifest("'coverage'", "NULL", "NULL", "NULL"))
            .rootCause().hasMessageContaining("export_manifest_on_check");
    }

    @Test
    void aBoundaryNeedsASubscription() {
        assertThatThrownBy(() -> manifest("NULL", "1", "NULL", "NULL"))
            .rootCause().hasMessageContaining("export_manifest_on_check");
    }

    @Test
    void anEntryAndAMetricAreNotBothSubscribed() {
        assertThatThrownBy(() -> manifest("'coverage'", "1", "'loading'", "'ready'"))
            .rootCause().hasMessageContaining("violates check constraint");
    }

    @Test
    void theMetricsConsumerHasItsCursor() {
        assertThat(Jdbc.exists(adminDs, "consumer", "SELECT 1 FROM core.event_consumer WHERE consumer_name = "
            + "'export-metrics'", ps -> {})).isTrue();
    }
}

package io.lumnik.hub.workflow.entry;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.event.RowEventGate.Emission;
import io.lumnik.hub.workflow.WorkflowManifestParser;
import io.lumnik.hub.workflow.WorkflowManifestStore;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2232: a Workflow with entries is a subscriber of its table's row events, and names the columns each event must
 * carry — its key and its status (export-on-workflow-entry spec §9).
 */
@QuarkusTest
class WorkflowEntryGateIT {

    private static final long TENANT = 1L;
    private static final String TABLE = "connector.t_gate_loading";

    @Inject RowEventGate gate;
    @Inject WorkflowManifestStore store;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final WorkflowManifestParser parser = new WorkflowManifestParser();

    @BeforeEach
    @AfterEach
    void clean() {
        Jdbc.update(adminDs, "clean", "DELETE FROM core.workflow_manifest WHERE tenant_id = ? AND on_table = ?", ps -> {
            ps.setLong(1, TENANT);
            ps.setString(2, TABLE);
        });
    }

    private static String workflow(String name, String key, String column, boolean entries) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Workflow
            metadata:
              name: %s
            spec:
              scope: logistics
              provenance: declared
              on:
                table: %s
                column: %s
                key: %s
              states:
                - { code: PREPARING, initial: true }
                - { code: READY }
            """.formatted(name, TABLE, column, key)
            + (entries ? "  entries:\n    - { name: ready, states: [READY] }\n" : "");
    }

    private void apply(String yaml) {
        store.upsert(TENANT, parser.parse(yaml), yaml, null);
    }

    @Test
    void a_workflow_with_entries_emits_and_carries_its_key_and_status() {
        apply(workflow("gate-loading", "loading_no", "status", true));
        assertThat(gate.emission(TENANT, TABLE)).isEqualTo(new Emission(true, List.of("loading_no", "status"), List.of()));
        assertThat(gate.enabled(TENANT, TABLE)).isTrue();
    }

    @Test
    void a_disabled_workflow_carries_nothing() {
        apply(workflow("gate-loading", "loading_no", "status", true));
        store.setEnabled(TENANT, "gate-loading", false);
        assertThat(gate.emission(TENANT, TABLE)).isEqualTo(new Emission(false, List.of(), List.of()));
    }

    @Test
    void a_workflow_without_entries_carries_nothing() {
        apply(workflow("gate-loading", "loading_no", "status", false));
        assertThat(gate.emission(TENANT, TABLE)).isEqualTo(new Emission(false, List.of(), List.of()));
    }

    @Test
    void two_workflows_carry_the_union_of_their_columns() {
        apply(workflow("gate-loading", "loading_no", "status", true));
        apply(workflow("gate-loading-ref", "ref", "state", true));
        assertThat(gate.emission(TENANT, TABLE).carried())
            .containsExactlyInAnyOrder("loading_no", "status", "ref", "state");
    }
}

package io.lumnik.hub.workflow;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * #2743: what a Workflow remembers of its documents belongs to one table, status column and key. Another address starts
 * again; the due date's column alone restarts the due alerts and nothing else.
 */
@QuarkusTest
class WorkflowMemoryIT {

    private static final long TENANT = 7743L;
    private static final String WF = "wf-memory-it";
    private static final String ORDERS = "connector.t_wfmem_orders";
    private static final String INVOICES = "connector.t_wfmem_invoices";
    private static final Instant NOW = Instant.parse("2026-10-20T12:00:00Z");

    @Inject WorkflowDormancySweep dormancy;
    @Inject WorkflowDueSweep due;
    @Inject WorkflowIngestionCheck check;
    @InjectSpy WorkflowDataTruth truth;
    @Inject WorkflowManifestStore manifests;
    @Inject WorkflowObservationStore observations;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    static String yaml(String table, String column, String key, String dueColumn) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Workflow
            metadata: { name: wf-memory-it }
            spec:
              scope: demo
              provenance: declared
              on: { table: %s, column: %s, key: %s }
              dormancy: { after: 1m }
            %s  states:
                - { code: OPEN, initial: true }
                - { code: CLOSED, terminal: true }
              transitions:
                - { from: [OPEN], to: CLOSED }
            """.formatted(table, column, key, dueColumn == null ? "" : "  due: { column: " + dueColumn + ", states: [OPEN] }\n");
    }

    private WorkflowManifestStore.Upserted apply(String table, String column, String key, String dueColumn) {
        return apply(yaml(table, column, key, dueColumn));
    }

    private WorkflowManifestStore.Upserted apply(String yaml) {
        return Jdbc.transaction(adminDs, "apply", (Jdbc.TxFunction<WorkflowManifestStore.Upserted>) c ->
            manifests.upsert(c, TENANT, new WorkflowManifestParser().parse(yaml), yaml, null));
    }

    @BeforeEach
    void seed() {
        clean();
        for (String table : List.of(ORDERS, INVOICES)) {
            execSql(adminDs, "CREATE TABLE " + table + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, num text, "
                + "ref text, stage text, phase text, due_on date, paid_by date, _ingested_at timestamptz NOT NULL DEFAULT now())");
        }
        execSql(adminDs, "INSERT INTO " + ORDERS + " (tenant_id, num, ref, stage, phase, due_on, paid_by) VALUES "
            + "(7743, 'D1', 'D1', 'OPEN', 'OPEN', '2026-10-10', '2026-10-10'), "
            + "(7743, 'D2', 'D2', 'CLOSED', 'OPEN', '2026-10-10', '2026-10-10')");
        execSql(adminDs, "INSERT INTO " + INVOICES + " (tenant_id, num, ref, stage, phase, due_on, paid_by) VALUES "
            + "(7743, 'D1', 'D1', 'OPEN', 'OPEN', '2026-10-10', '2026-10-10'), "
            + "(7743, 'D2', 'D2', 'OPEN', 'OPEN', '2026-10-10', '2026-10-10')");
    }

    @AfterEach
    void clean() {
        manifests.delete(TENANT, WF);
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE tenant_id = 7743");
        execSql(adminDs, "DROP TABLE IF EXISTS " + ORDERS);
        execSql(adminDs, "DROP TABLE IF EXISTS " + INVOICES);
    }

    /** Both sweeps have seen the documents, D1 has moved once, and its clock runs since long ago. */
    private void live() {
        apply(ORDERS, "stage", "num", "due_on");
        dormancy.sweepNow();
        execSql(adminDs, "INSERT INTO core.workflow_transition (tenant_id, workflow_name, doc_key, from_state, to_state, "
            + "observed_at) VALUES (7743, '" + WF + "', 'D1', 'CLOSED', 'OPEN', now() - interval '180 days')");
        execSql(adminDs, "UPDATE core.workflow_observation SET since = now() - interval '180 days', "
            + "first_observed_at = now() - interval '200 days' WHERE tenant_id = 7743");
        dormancy.sweepNow();   // D1 is told dormant
        due.sweepAt(NOW);      // D1 is told overdue
        assertThat(told("dormant")).containsExactly("D1");
        assertThat(told("overdue")).containsExactly("D1");
    }

    private List<String> told(String kind) {
        return Jdbc.query(adminDs, "told", "SELECT entity_key FROM core.event_outbox WHERE tenant_id = ? AND event_type = ? "
            + "ORDER BY id", ps -> {
                ps.setLong(1, TENANT);
                ps.setString(2, "decision." + kind + "." + WF);
            }, rs -> rs.getString(1));
    }

    private long count(String table) {
        return scalar(adminDs, "SELECT count(*) FROM core." + table + " WHERE tenant_id = 7743 AND workflow_name = '" + WF + "'");
    }

    private static Instant daysAgo(int days) {
        return Instant.now().minusSeconds(days * 86_400L);
    }

    @ParameterizedTest(name = "{0}.{1}, key {2}")
    @CsvSource({
        "connector.t_wfmem_invoices, stage, num",   // another table
        "connector.t_wfmem_orders,   phase, num",   // another status column
        "connector.t_wfmem_orders,   stage, ref"})  // another key
    void anotherAddressStartsAgain(String table, String column, String key) {
        live();

        apply(table, column, key, "due_on");

        assertThat(count("workflow_observation")).isZero();
        assertThat(count("workflow_transition")).as("the moves of other documents").isZero();
        assertThat(count("workflow_due_alert")).isZero();

        dormancy.sweepNow();
        due.sweepAt(NOW);
        assertThat(count("workflow_transition")).as("no move was seen").isZero();
        assertThat(observations.loadAll(TENANT, WF).values()).hasSize(2)
            .allSatisfy(o -> assertThat(o.since()).isAfter(daysAgo(1)));
        assertThat(told("dormant")).as("nothing is dormant before the threshold").containsExactly("D1");
        assertThat(told("overdue")).as("D1 is late there too")
            .filteredOn("D1"::equals).hasSize(2);
    }

    @Test
    void appliedAgainUnchangedItRemembersEverything() {
        live();
        apply(ORDERS, "stage", "num", "due_on");
        dormancy.sweepNow();
        due.sweepAt(NOW);

        assertThat(told("dormant")).containsExactly("D1");
        assertThat(told("overdue")).containsExactly("D1");
        assertThat(count("workflow_transition")).isEqualTo(1);
        assertThat(observations.loadAll(TENANT, WF).get("D1").since()).isBefore(daysAgo(100));
    }

    @Test
    void anotherDueColumnRestartsTheDueAlertsOnly() {
        live();
        apply(ORDERS, "stage", "num", "paid_by");
        dormancy.sweepNow();
        due.sweepAt(NOW);

        assertThat(told("overdue")).as("the same day, on another column: another deadline").containsExactly("D1", "D1");
        assertThat(told("dormant")).containsExactly("D1");
        assertThat(count("workflow_transition")).isEqualTo(1);
        assertThat(observations.loadAll(TENANT, WF).get("D1").since()).isBefore(daysAgo(100));
    }

    /** Rows a sweep of an earlier version wrote back after a removal: the name applied again does not take them. */
    @Test
    void aNewWorkflowTakesNothingLeftUnderItsName() {
        live();
        execSql(adminDs, "DELETE FROM core.workflow_manifest WHERE tenant_id = 7743");
        assertThat(count("workflow_observation")).isEqualTo(2);

        apply(ORDERS, "stage", "num", "due_on");

        assertThat(count("workflow_observation")).isZero();
        assertThat(count("workflow_transition")).isZero();
        assertThat(count("workflow_due_alert")).isZero();
    }

    // ---- a sweep under way (the guard)

    /** Runs {@code change} once, the first time a sweep has written a page of this class's Workflow. */
    private void betweenTwoPages(Runnable change) {
        AtomicBoolean done = new AtomicBoolean();
        dormancy.pageRows(1);
        dormancy.afterPage(() -> {
            if (count("workflow_observation") == 1 && !done.getAndSet(true)) change.run();
        });
        try {
            dormancy.sweepNow();
        } finally {
            dormancy.pageRows(1_000);
            dormancy.afterPage(() -> {});
        }
        assertThat(done).as("a page was written before the change").isTrue();
    }

    /** Runs {@code change} once, after a due sweep has read the manifest and before it reads the documents. */
    private void underTheDueSweep(Runnable change) {
        AtomicBoolean done = new AtomicBoolean();
        due.beforeRead(() -> {
            if (!done.getAndSet(true)) change.run();
        });
        try {
            due.sweepAt(NOW);
        } finally {
            due.beforeRead(() -> {});
        }
        assertThat(done).as("the change ran under the sweep").isTrue();
    }

    @Test
    void removedBetweenTwoPagesNothingComesBack() {
        apply(ORDERS, "stage", "num", null);
        betweenTwoPages(() -> manifests.delete(TENANT, WF));
        assertThat(count("workflow_observation")).isZero();
    }

    /** The very same manifest: only the guard tells the new Workflow from the one the sweep read. */
    @Test
    void removedThenCreatedAgainBetweenTwoPagesTheOldSweepWritesNothingInTheNew() {
        apply(ORDERS, "stage", "num", null);
        betweenTwoPages(() -> {
            manifests.delete(TENANT, WF);
            apply(ORDERS, "stage", "num", null);
        });
        assertThat(count("workflow_observation")).as("the old sweep in the new Workflow").isZero();

        dormancy.sweepNow();
        assertThat(count("workflow_observation")).as("its own sweep").isEqualTo(2);
    }

    /** The removal and the creation are not committed when the page asks: it waits for them, then writes nothing. */
    @Test
    void aPageWaitsForARemovalUnderWay() throws Exception {
        apply(ORDERS, "stage", "num", null);
        String yaml = yaml(ORDERS, "stage", "num", null);
        CompletableFuture<?>[] sweep = new CompletableFuture<?>[1];
        Jdbc.transaction(adminDs, "removal", c -> {
            Jdbc.update(c, "rm", "DELETE FROM core.workflow_manifest WHERE tenant_id = 7743", ps -> {});
            manifests.upsert(c, TENANT, new WorkflowManifestParser().parse(yaml), yaml, null);
            sweep[0] = CompletableFuture.runAsync(dormancy::sweepNow, TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, c);
        });
        sweep[0].get(30, TimeUnit.SECONDS);
        assertThat(count("workflow_observation")).isZero();
    }

    /** The due date's column alone, under a due sweep: it writes nothing more, and the dormancy goes on as it was. */
    @Test
    void anotherDueColumnUnderASweepStopsItAndKeepsTheDormancy() {
        live();
        execSql(adminDs, "UPDATE " + ORDERS + " SET due_on = '2026-10-11' WHERE num = 'D1'");   // fresh on the old column
        underTheDueSweep(() -> apply(ORDERS, "stage", "num", "paid_by"));
        assertThat(told("overdue")).as("the old sweep tells nothing on the old column").containsExactly("D1");
        assertThat(count("workflow_due_alert")).as("nor remembers it").isZero();

        due.sweepAt(NOW);
        assertThat(told("overdue")).as("told on the new column").containsExactly("D1", "D1");
        assertThat(dueAlert()).isEqualTo(Instant.parse("2026-10-11T00:00:00Z"));   // paid_by, 10 October, its day over
        dormancy.sweepNow();
        assertThat(told("dormant")).containsExactly("D1");
        assertThat(count("workflow_transition")).isEqualTo(1);
        assertThat(observations.loadAll(TENANT, WF).get("D1").since()).isBefore(daysAgo(100));
    }

    /** The dormancy sweep reads the old manifest too: it stops, and the next one goes on with the same clocks. */
    @Test
    void anotherDueColumnBetweenTwoPagesStopsTheDormancySweepAsWell() {
        apply(ORDERS, "stage", "num", "due_on");
        betweenTwoPages(() -> apply(ORDERS, "stage", "num", "paid_by"));
        assertThat(count("workflow_observation")).as("kept, not added to").isEqualTo(1);
        dormancy.sweepNow();
        assertThat(count("workflow_observation")).isEqualTo(2);
    }

    /** The due sweep, removed and created again under it: the same name is not the same Workflow. */
    @Test
    void createdAgainUnderADueSweepItTellsNothingForTheNew() {
        apply(ORDERS, "stage", "num", "due_on");
        underTheDueSweep(() -> {
            manifests.delete(TENANT, WF);
            apply(ORDERS, "stage", "num", "due_on");
        });
        assertThat(count("workflow_due_alert")).isZero();
        assertThat(told("overdue")).isEmpty();
        due.sweepAt(NOW);
        assertThat(told("overdue")).containsExactly("D1");
    }

    /** An apply's report lands after its commit: a Workflow created since under the same name does not take it. */
    @Test
    void theReportOfAnEarlierApplyIsNotTheNewWorkflows() {
        UUID before = apply(ORDERS, "stage", "num", null).guard();
        manifests.rememberReported(TENANT, WF, before, List.of("LOST"));
        assertThat(count("workflow_undeclared_value")).isEqualTo(1);
        manifests.delete(TENANT, WF);
        UUID after = apply(ORDERS, "stage", "num", null).guard();

        manifests.rememberReported(TENANT, WF, before, List.of("LOST"));

        assertThat(after).isNotEqualTo(before);
        assertThat(count("workflow_undeclared_value")).isZero();
        assertThat(apply(ORDERS, "stage", "num", null).guard()).as("applied again unchanged").isEqualTo(after);
    }

    /** The ingestion check judged the old Workflow's data: a new one under the same name hears of it from its own check. */
    @Test
    void createdAgainUnderAnIngestionCheckItIsToldNothingForTheNew() {
        String yaml = yaml(ORDERS, "stage", "num", null).replace("  dormancy:", "  check: { trigger: ingestion }\n  dormancy:");
        apply(yaml);
        execSql(adminDs, "INSERT INTO " + ORDERS + " (tenant_id, num, stage) VALUES (7743, 'D3', 'LOST')");
        AtomicBoolean done = new AtomicBoolean();
        doAnswer(inv -> {
            Object report = inv.callRealMethod();
            if (!done.getAndSet(true)) {
                manifests.delete(TENANT, WF);
                apply(yaml);
            }
            return report;
        }).when(truth).checkValues(eq(TENANT), any());

        check.checkAfterImport(TENANT, ORDERS);
        assertThat(done).isTrue();
        assertThat(count("workflow_undeclared_value")).as("the old check in the new Workflow").isZero();

        check.checkAfterImport(TENANT, ORDERS);
        assertThat(count("workflow_undeclared_value")).as("its own check").isEqualTo(1);
    }

    /** V156 on a hub where a sweep had written rows back after a removal: theirs go, a declared Workflow's stay. */
    @Test
    void theMigrationClearsWhatBelongsToNoWorkflow() throws Exception {
        live();
        String orphans = migration().replaceAll("(?m)^\\s*--.*$", "");
        orphans = orphans.substring(orphans.indexOf("DELETE"));
        execSql(adminDs, orphans);
        assertThat(count("workflow_observation")).as("declared").isEqualTo(2);

        execSql(adminDs, "INSERT INTO core.workflow_undeclared_value (tenant_id, workflow_name, value) VALUES (7743, '" + WF
            + "', 'LOST')");
        execSql(adminDs, "DELETE FROM core.workflow_manifest WHERE tenant_id = 7743");
        execSql(adminDs, orphans);
        for (String ledger : List.of("workflow_observation", "workflow_transition", "workflow_due_alert",
                "workflow_undeclared_value")) assertThat(count(ledger)).as(ledger).isZero();
    }

    private static String migration() throws IOException {
        try (InputStream in = WorkflowMemoryIT.class.getResourceAsStream(
                "/db/migration/core/V156__workflow_memory_guard.sql")) {
            return new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Runs {@code rival} while a first apply is not committed yet, an observation written before the rival goes on. */
    private void besideAFirstApply(String yaml, Runnable rival) throws Exception {
        CompletableFuture<?>[] running = new CompletableFuture<?>[1];
        Jdbc.transaction(adminDs, "first apply", c -> {
            manifests.upsert(c, TENANT, new WorkflowManifestParser().parse(yaml), yaml, null);
            running[0] = CompletableFuture.runAsync(rival, TestThreads.OWN);
            LockWaits.awaitBlockedBy(adminDs, c);
            // the sweep's, committed with the Workflow: there when the rival goes on, whatever it had read before
            observations.insertNew(c, TENANT, WF, Map.of("D1", "OPEN"), NOW);
        });
        running[0].get(30, TimeUnit.SECONDS);
    }

    /** The name is free when both begin: the second still finds the first one's Workflow, unchanged. */
    @Test
    void twoFirstAppliesOfTheSameManifestKeepWhatWasSeenBetweenThem() throws Exception {
        String yaml = yaml(ORDERS, "stage", "num", null);
        besideAFirstApply(yaml, () -> apply(yaml));
        assertThat(observations.loadAll(TENANT, WF)).containsOnlyKeys("D1");
    }

    /** A removal beside a first apply removes it all or nothing: never the memory of a Workflow that stays. */
    @Test
    void aRemovalBesideAFirstApplyLeavesNoWorkflowWithoutItsMemory() throws Exception {
        besideAFirstApply(yaml(ORDERS, "stage", "num", null), () -> manifests.delete(TENANT, WF));
        assertThat(manifests.findYaml(TENANT, WF)).isEmpty();
        assertThat(count("workflow_observation")).isZero();
    }

    @Test
    void theApplySaysWhatItCleared() {
        live();
        assertThat(apply(ORDERS, "stage", "num", "due_on").cleared()).isEmpty();
        assertThat(apply(ORDERS, "stage", "num", "paid_by").cleared()).hasValueSatisfying(s -> assertThat(s).startsWith("the due date's column"));
        assertThat(apply(INVOICES, "stage", "num", "paid_by").cleared()).hasValueSatisfying(s -> assertThat(s).startsWith("the table"));
        assertThat(apply(ORDERS, "stage", "num", "paid_by").cleared()).as("nothing was remembered yet").isEmpty();
    }

    /** The scope is no part of the address: the memory stays. But the sweep that read the old one says nothing in it. */
    @Test
    void anotherScopeUnderADueSweepIsNotToldInTheOldOne() {
        apply(ORDERS, "stage", "num", "due_on");
        underTheDueSweep(() -> apply(yaml(ORDERS, "stage", "num", "due_on").replace("scope: demo", "scope: other")));
        assertThat(told("overdue")).isEmpty();

        due.sweepAt(NOW);
        assertThat(told("overdue")).containsExactly("D1");
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE tenant_id = 7743 "
            + "AND visible_scopes = '{other}'")).isEqualTo(1);
    }

    /** A threshold raised between two pages: the old sweep stops, and the clocks go on. */
    @Test
    void anotherThresholdBetweenTwoPagesKeepsTheMemory() {
        apply(ORDERS, "stage", "num", null);
        betweenTwoPages(() -> apply(yaml(ORDERS, "stage", "num", null).replace("after: 1m", "after: 30d")));
        assertThat(count("workflow_observation")).as("kept, not added to").isEqualTo(1);
    }

    /** The hub's log says to apply again a manifest it no longer reads: on the same address, that forgets nothing. */
    @Test
    void aStoredManifestTheHubNoLongerReadsKeepsItsMemory() {
        live();
        execSql(adminDs, "UPDATE core.workflow_manifest SET yaml_text = replace(yaml_text, 'provenance: declared', "
            + "'provenance: guessed') WHERE tenant_id = 7743");
        assertThatThrownBy(() -> new WorkflowManifestParser().parse(manifests.findYaml(TENANT, WF).orElseThrow()))
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(apply(ORDERS, "stage", "num", "due_on").cleared()).isEmpty();

        assertThat(count("workflow_observation")).isEqualTo(2);
        assertThat(count("workflow_due_alert")).isEqualTo(1);
    }

    /** Most ticks change nothing: such a page takes no lock on the Workflow (a row lock would show in xmax). */
    @Test
    void aTickThatChangesNothingLocksNothing() {
        live();
        String xmax = "SELECT xmax::text::bigint FROM core.workflow_manifest WHERE tenant_id = 7743";
        long before = scalar(adminDs, xmax);
        dormancy.sweepNow();
        assertThat(scalar(adminDs, xmax)).isEqualTo(before);

        execSql(adminDs, "INSERT INTO " + ORDERS + " (tenant_id, num, stage) VALUES (7743, 'D1', 'CLOSED')");
        dormancy.sweepNow();
        assertThat(scalar(adminDs, xmax)).as("a move does").isNotEqualTo(before);
    }

    private Instant dueAlert() {
        return Jdbc.queryOne(adminDs, "due", "SELECT due_at FROM core.workflow_due_alert WHERE tenant_id = 7743", ps -> {},
            rs -> Jdbc.instant(rs, 1)).orElseThrow();
    }
}

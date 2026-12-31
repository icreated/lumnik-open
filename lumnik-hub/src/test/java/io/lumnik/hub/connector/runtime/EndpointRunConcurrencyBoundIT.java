package io.lumnik.hub.connector.runtime;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.testsupport.TenantPause;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.event.consumer.SchedulerPausedProfile;
import io.lumnik.hub.run.RunLock;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.lumnik.hub.testsupport.EventItSupport.runInTxAsSystem;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * #897: every endpoint run holds an {@code admin} connection for its whole life (its {@link RunLock})
 * and its chunks borrow another from the SAME pool. A scheduled fan-out with more endpoints than the
 * pool has slots was a hold-and-wait: the locks filled the pool, the chunk writes timed out, and the
 * endpoints started last failed with "advisory lock error".
 *
 * <p>The pool is shrunk to four slots and the connector given six endpoints — the shape of a
 * 25-table {@code jdbc-generic} manifest against the default pool of 20, at a size a test can
 * afford — and the bound to two runs, two slots each. The scheduler is off so nothing else borrows
 * from the pool, or takes a place, while a fan-out runs.
 */
@QuarkusTest
@TestProfile(EndpointRunConcurrencyBoundIT.SmallAdminPool.class)
class EndpointRunConcurrencyBoundIT {

    private static final int ENDPOINTS = 6;
    private static final int PLACES = 2;
    private static final RunTrigger SCHEDULE = QueuedRunFixtures.SCHEDULE;

    public static class SmallAdminPool extends SchedulerPausedProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("quarkus.datasource.\"admin\".jdbc.max-size", "4");
            overrides.put("lumnik.connector.max-concurrent-scheduled-runs", Integer.toString(PLACES));
            return overrides;
        }
    }

    @Inject ConnectorEngine engine;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject UserTransaction utx;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Test
    void a_fan_out_wider_than_the_admin_pool_completes_every_endpoint() throws Exception {
        UUID connectorId = csvConnectorWithEndpoints(ENDPOINTS);

        // ConnectorScheduler's own call: the scheduled fan-out.
        engine.submitAsync(connectorId, SCHEDULE).get(3, TimeUnit.MINUTES);

        assertThat(outcomes(connectorId))
            .as("one run per endpoint, and none of them failed because the pool was full")
            .hasSize(ENDPOINTS)
            .containsOnly("Completed");
        assertThat(engine.scheduledRunPlaces().freePlaces()).as("every place came back").isEqualTo(PLACES);
    }

    @Test
    void an_endpoint_waiting_for_a_place_has_no_run_row_until_it_gets_one() throws Exception {
        UUID connectorId = csvConnectorWithEndpoints(1);
        RunPlaces places = engine.scheduledRunPlaces();
        HeldPlaces held = new HeldPlaces(places);
        assertThat(held.count()).isEqualTo(PLACES);
        Future<RunStatus> fanOut;
        try {
            fanOut = engine.submitAsync(connectorId, SCHEDULE);
            await().atMost(Duration.ofSeconds(30)).until(places::anyWaiting);   // the fan-out waits

            // Not a Running row with no lock behind it: RunReaper would fail that one on its next tick.
            assertThat(outcomes(connectorId)).as("no row while the endpoint waits").isEmpty();
            assertThat(engine.hasPendingFanOut(connectorId)).isTrue();
        } finally {
            held.giveBack();
        }

        assertThat(fanOut.get(1, TimeUnit.MINUTES)).isInstanceOf(RunStatus.Completed.class);
        assertThat(outcomes(connectorId)).containsExactly("Completed");
        assertThat(engine.hasPendingFanOut(connectorId)).isFalse();
        assertThat(places.freePlaces()).isEqualTo(PLACES);
    }

    @Test
    void an_interrupted_wait_writes_no_row_and_keeps_no_place() throws Exception {
        UUID connectorId = csvConnectorWithEndpoints(1);
        RunPlaces places = engine.scheduledRunPlaces();
        HeldPlaces held = new HeldPlaces(places);
        try {
            Future<RunStatus> fanOut = engine.submitAsync(connectorId, SCHEDULE);
            await().atMost(Duration.ofSeconds(30)).until(places::anyWaiting);   // the fan-out waits

            fanOut.cancel(true);   // what onStop's shutdownNow does to it at hub shutdown
            await().atMost(Duration.ofSeconds(30)).until(() -> !engine.hasPendingFanOut(connectorId));
        } finally {
            held.giveBack();
        }

        assertThat(outcomes(connectorId)).as("an endpoint that never got its place never got a row").isEmpty();
        assertThat(places.freePlaces()).isEqualTo(PLACES);
    }

    /** Paused, or its schedule removed, moved, or removed then put back (#2868): the slot it waited for is not owed any more. */
    @ParameterizedTest
    @ValueSource(strings = {"enabled = false", "schedule = NULL", "schedule = '5 5 5 5 *', scheduled_since = now()", "scheduled_since = now()",
        "its tenant paused, then back"})
    void a_connector_changed_while_its_endpoint_waited_starts_nothing(String change) throws Exception {
        UUID connectorId = csvConnectorWithEndpoints(1);
        RunPlaces places = engine.scheduledRunPlaces();
        HeldPlaces held = new HeldPlaces(places);
        Future<RunStatus> fanOut;
        try {
            fanOut = engine.submitAsync(connectorId, SCHEDULE);
            await().atMost(Duration.ofSeconds(30)).until(places::anyWaiting);   // the fan-out waits
            if (change.startsWith("its tenant")) {   // a slot missed in a pause is not made up (#2869)
                TenantPause.pause(adminDs, 1);
                TenantPause.resume(adminDs, 1);
            } else {
                Jdbc.update(adminDs, "change connector", "UPDATE connector.connector SET " + change + " WHERE id = ?",
                    ps -> ps.setObject(1, connectorId));
            }
            held.giveBack();
            fanOut.get(1, TimeUnit.MINUTES);
        } finally {
            held.giveBack();
            TenantPause.forget(adminDs, 1);
        }

        assertThat(outcomes(connectorId)).as("resolved before the change, started after it: not at all").isEmpty();
        assertThat(places.freePlaces()).isEqualTo(PLACES);
    }

    @Test
    void an_endpoint_run_while_it_waited_is_not_run_again_for_the_same_slot() throws Exception {
        UUID connectorId = csvConnectorWithEndpoints(1);
        RunPlaces places = engine.scheduledRunPlaces();
        HeldPlaces held = new HeldPlaces(places);
        Future<RunStatus> fanOut;
        try {
            fanOut = engine.submitAsync(connectorId, SCHEDULE);
            await().atMost(Duration.ofSeconds(30)).until(places::anyWaiting);   // the fan-out waits
            // A manual run takes no place: it runs the endpoint while the scheduled one waits — as
            // another replica's fan-out for the same slot would, having seen no row yet.
            assertThat(engine.runSync(connectorId, new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Completed.class);
        } finally {
            held.giveBack();
        }

        fanOut.get(1, TimeUnit.MINUTES);
        assertThat(outcomes(connectorId)).as("the manual run, and no second one for this slot").containsExactly("Completed");
    }

    /**
     * #2107: a run skipped at birth — another held the endpoint — never ran, so the slot is still owed. Counted as
     * having run, four concurrent fan-outs of one connector each found the others' skips and none ingested.
     */
    @Test
    @Timeout(60)
    void a_run_skipped_at_birth_while_it_waited_does_not_count_as_the_slot_having_run() throws Exception {
        UUID connectorId = csvConnectorWithEndpoints(1);
        UUID endpointId = Jdbc.query(adminDs, "endpoint of", "SELECT id FROM connector.connector_endpoint WHERE connector_id = ?",
            ps -> ps.setObject(1, connectorId), rs -> rs.getObject(1, UUID.class)).get(0);
        RunPlaces places = engine.scheduledRunPlaces();
        HeldPlaces held = new HeldPlaces(places);
        Future<RunStatus> fanOut;
        try {
            fanOut = engine.submitAsync(connectorId, SCHEDULE);
            await().atMost(Duration.ofSeconds(30)).until(places::anyWaiting);   // the fan-out waits
            try (RunLock busy = RunLock.tryAcquire(adminDs, endpointId)) {
                assertThat(busy).as("the test holds the endpoint").isNotNull();
                assertThat(engine.runSync(connectorId, new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Cancelled.class);
            }
        } finally {
            held.giveBack();
        }

        assertThat(fanOut.get(1, TimeUnit.MINUTES)).isInstanceOf(RunStatus.Completed.class);
        assertThat(outcomes(connectorId)).as("the skip, then the slot's own run")
            .containsExactlyInAnyOrder("Cancelled — skipped: another run is already active for this endpoint", "Completed");
    }

    @Test
    @Timeout(60)
    void the_manual_door_takes_no_place() throws Exception {
        UUID connectorId = csvConnectorWithEndpoints(2);
        RunPlaces places = engine.scheduledRunPlaces();
        HeldPlaces held = new HeldPlaces(places);
        try {
            // lm connector run's own call: it would hang here if it waited for the scheduler's bound.
            assertThat(engine.submitRun(connectorId, new RunTrigger.Manual(1L))).hasSize(2);
            await().atMost(Duration.ofSeconds(30)).until(() -> outcomes(connectorId).equals(List.of("Completed", "Completed")));
        } finally {
            held.giveBack();
        }
    }

    /**
     * #2576: a run holds two {@code admin} slots at most — its lock and one more — as the bound counts them. A full
     * refresh's publication asked the row-event gate for a third inside its transaction: with the bound's other run
     * holding its two, the gate waited out the pool's timeout, found no subscription, and the rows went out without
     * their events.
     */
    @Test
    @Timeout(60)
    void a_run_left_the_two_slots_the_bound_counts_publishes_every_event() throws Exception {
        UUID connectorId = csvConnectorWithEndpoints(1);
        String table = "connector.t_" + Jdbc.query(adminDs, "endpoint table",
            "SELECT config->>'name' FROM connector.connector_endpoint WHERE connector_id = ?",
            ps -> ps.setObject(1, connectorId), rs -> rs.getString(1)).get(0);
        Jdbc.update(adminDs, "subscribe", "INSERT INTO core.notification_rule "
            + "(tenant_id, event_pattern, recipient, enabled, entity_filter) VALUES (1, ?, 'it@run-bound.local', TRUE, ?)",
            ps -> {
                ps.setString(1, RowEventGate.DATA_ROW_CHANGED);
                ps.setString(2, table);
            });
        try (Connection _ = adminDs.getConnection(); Connection _ = adminDs.getConnection()) {   // the other run's two
            assertThat(engine.runSync(connectorId, new RunTrigger.Manual(1L))).isInstanceOf(RunStatus.Completed.class);
        } finally {
            Jdbc.update(adminDs, "unsubscribe", "DELETE FROM core.notification_rule WHERE entity_filter = ?",
                ps -> ps.setString(1, table));
        }

        assertThat(scalar(adminDs, "SELECT count(*) FROM core.event_outbox WHERE entity = '" + table + "'"))
            .as("one event per row of the file").isEqualTo(3);
    }

    private List<String> outcomes(UUID connectorId) {
        return Jdbc.query(adminDs, "EndpointRunConcurrencyBoundIT runs",
            "SELECT status || COALESCE(' — ' || error_message, '') FROM connector.connector_run WHERE connector_id = ?",
            ps -> ps.setObject(1, connectorId), rs -> rs.getString(1));
    }

    private UUID csvConnectorWithEndpoints(int count) throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        Path dir = Files.createTempDirectory("run_bound_it_");
        dir.toFile().deleteOnExit();
        return QueuedRunFixtures.scheduled(adminDs, runInTxAsSystem(utx, () -> {
            Connector c = new Connector();
            c.setTenantId(1L);
            c.setName("run-bound-" + suffix);
            c.setTypeId("csv-file");
            c.setConfig(Map.of("kind", "csv-file", "parser", Map.of("has_header", true)));
            connectors.persist(c);
            connectors.flush();
            for (int i = 0; i < count; i++) {
                Path file = dir.resolve("e" + i + ".csv");
                // Not "id": it collides with DynamicTableWriter's own BIGSERIAL column.
                Files.writeString(file, "row_id,label\n1,a\n2,b\n3,c\n");
                file.toFile().deleteOnExit();
                ConnectorEndpoint ep = new ConnectorEndpoint();
                ep.setTenantId(1L);
                ep.setConnectorId(c.getId());
                ep.setName("e" + i);
                ep.setMethod("GET");
                ep.setPath(file.toString());
                ep.setEnabled(true);
                // The endpoint's config is laid over the connector's (EffectiveConfig): one file each.
                ep.setConfig(Map.of(
                    "name", "rb" + i + "_" + suffix,
                    "transport", Map.of("kind", "local", "path", file.toString())));
                endpoints.persist(ep);
            }
            endpoints.flush();
            return c.getId();
        }));
    }
}

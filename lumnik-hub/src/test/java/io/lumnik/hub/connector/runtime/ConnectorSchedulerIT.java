package io.lumnik.hub.connector.runtime;

import java.util.Optional;
import io.quarkus.agroal.DataSource;
import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.testsupport.TenantPause;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.repository.ConnectorRunRepository;
import io.lumnik.hub.testsupport.EventItSupport;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@QuarkusTest
class ConnectorSchedulerIT {

  @Inject ConnectorScheduler scheduler;
  @Inject ConnectorRepository connectors;
  @Inject ConnectorRunRepository runs;
  @Inject UserTransaction utx;
  @Inject ConnectorEngine engine;
  @Inject @DataSource("admin") AgroalDataSource adminDs;

  private final List<UUID> created = new ArrayList<>();

  /** Left scheduled, they would run each minute among the tests that follow; a run still going would write among them. */
  @AfterEach
  void unschedule() {
    execSql(adminDs, "UPDATE connector.connector SET schedule = NULL WHERE name LIKE 'scheduled-%'");
    RunPlaces places = engine.scheduledRunPlaces();
    await().atMost(Duration.ofSeconds(30)).until(() -> created.stream().noneMatch(engine::hasPendingFanOut)
        && places.freePlaces() == places.total());
  }

  @Test
  void due_connector_with_no_inflight_run_is_listed_and_submitted() {
    // Every-minute cron, last ran 2 minutes ago → due now.
    UUID id = EventItSupport.runInTxAsSystem(utx, () -> {
      UUID cid = newConnector("* * * * *");
      seedRun(cid, "Completed", Instant.now().minusSeconds(120));
      return cid;
    });
    execSql(adminDs, "UPDATE connector.connector SET scheduled_since = now() - INTERVAL '1 day' WHERE id = '" + id + "'");

    assertThat(scheduler.listDueConnectors().stream().map(ConnectorScheduler.DueConnector::id))
        .as("an idle, due connector must be listed")
        .contains(id);

    assertThat(scheduler.tick())
        .as("tick submits the due connector")
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  void connector_with_run_in_flight_is_excluded() {
    UUID id = EventItSupport.runInTxAsSystem(utx, () -> {
      UUID cid = newConnector("* * * * *");
      seedRun(cid, "Running", Instant.now().minusSeconds(120));   // in flight
      return cid;
    });

    assertThat(scheduler.listDueConnectors().stream().map(ConnectorScheduler.DueConnector::id))
        .as("a connector with a Running run must NOT be picked up again")
        .doesNotContain(id);
  }

  @Test
  void due_connector_outside_its_window_is_skipped_not_submitted() throws Exception {
    // P10 wiring: due by cron, but the window [now+2h, now+3h) excludes now — the
    // scheduler must skip it (and never queue it). The gate itself is unit-tested in
    // RunWindowTest; THIS pins that tick() actually consults it.
    LocalTime plus2 = LocalTime.now(ZoneOffset.UTC).plusHours(2).withSecond(0).withNano(0);
    String window = "%02d:%02d-%02d:%02d".formatted(
        plus2.getHour(), plus2.getMinute(), plus2.plusHours(1).getHour(), plus2.plusHours(1).getMinute());

    UUID id = EventItSupport.runInTxAsSystem(utx, () -> {
      UUID cid = newConnector("* * * * *");
      connectors.findById(cid).setRunWindow(window); // managed entity, same tx — dirty-checked
      seedRun(cid, "Completed", Instant.now().minusSeconds(120));
      return cid;
    });

    var due = scheduler.listDueConnectors().stream()
        .filter(d -> d.id().equals(id)).findFirst();
    assertThat(due).as("the window never filters the LISTING (SQL) — only the gate").isPresent();
    assertThat(due.get().window()).isEqualTo(window);

    long runsBefore = countRuns(id);
    scheduler.tick();
    Thread.sleep(1500); // submitAsync would have created the run row by now
    assertThat(countRuns(id))
        .as("a due-but-outside-window connector must not gain a run")
        .isEqualTo(runsBefore);
  }

  /** #2869: a paused tenant's connectors start nothing, and the slot missed in the pause is not made up. */
  @Test
  void a_paused_tenants_connector_waits_and_owes_no_slot() {
    UUID id = EventItSupport.runInTxAsSystem(utx, () -> newConnector("0 0 1 1 *"));
    TenantPause.pause(adminDs, 1);
    try {
      assertThat(listed(id)).isEmpty();
      TenantPause.resume(adminDs, 1);
      Instant back = Instant.now();
      assertThat(listed(id)).get().satisfies(d -> assertThat(d.since()).isBetween(back.minusSeconds(60), back.plusSeconds(60)));
    } finally {
      TenantPause.forget(adminDs, 1);
    }
  }

  /** #2868: a schedule moved to an hour already past today starts at its next slot; the same one applied again owes what it did. */
  @Test
  void a_schedule_counts_from_the_day_it_was_given() {
    UUID id = EventItSupport.runInTxAsSystem(utx, () -> newConnector("0 6 * * *"));
    execSql(adminDs, "UPDATE connector.connector SET scheduled_since = now() - INTERVAL '3 days' WHERE id = '" + id + "'");
    Instant long_ago = listed(id).orElseThrow().since();

    schedule(id, "0 6 * * *");
    assertThat(listed(id).orElseThrow().since()).isEqualTo(long_ago);
    schedule(id, "* * * * *");
    assertThat(listed(id).orElseThrow().since()).isAfter(long_ago.plusSeconds(86_400));
  }

  private Optional<ConnectorScheduler.DueConnector> listed(UUID id) {
    return scheduler.listDueConnectors().stream().filter(d -> d.id().equals(id)).findFirst();
  }

  private void schedule(UUID id, String cron) {
    EventItSupport.runInTxAsSystem(utx, () -> {
      connectors.findById(id).setSchedule(cron);
      return null;
    });
  }

  private long countRuns(UUID connectorId) {
    return EventItSupport.runInTxAsSystem(utx, () ->
        runs.count("connectorId = ?1", connectorId));
  }

  // ── helpers ──────────────────────────────────────────────────────────────────

  private UUID newConnector(String cron) {
    Connector c = new Connector();
    c.setTenantId(1L);
    c.setName("scheduled-" + System.nanoTime());
    c.setTypeId("hello-world");
    c.setConfig(Map.of("count", 1));
    c.setSchedule(cron);
    c.setEnabled(true);
    connectors.persist(c);
    connectors.flush();
    created.add(c.getId());
    return c.getId();
  }

  private void seedRun(UUID connectorId, String status, Instant startedAt) {
    ConnectorRun r = new ConnectorRun();
    r.setTenantId(1L);
    r.setConnectorId(connectorId);
    r.setStatus(status);
    r.setSyncMode("FullRefresh");
    r.setStartedAt(startedAt);
    r.setTriggeredBy("SCHEDULE");
    runs.persist(r);
    runs.flush();
  }
}

package io.lumnik.hub.connector.runtime;

import io.lumnik.hub.tenant.PausedTenants;
import com.cronutils.model.CronType;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.model.time.ExecutionTime;
import com.cronutils.parser.CronParser;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunTrigger;
import io.lumnik.hub.connector.domain.ConnectorRunStatus;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP;

/**
 * Cross-tenant scheduler: ticks every minute, and for each enabled connector with a cron
 * schedule, submits a run ONLY if the cron is actually due and no run is already in flight.
 *
 * <p>Uses the admin datasource (BYPASSRLS) so the query spans all tenants without a tenant
 * session variable. Cron uses the UNIX 5-field dialect — same as the {@code CronField} config
 * validator, the format connectors are validated against.
 *
 * <p><b>Endpoint scheduling decision (unified-engine Phase 1):</b> the scheduler still selects
 * due <em>connectors</em> at the connector-level cron and delegates to
 * {@link ConnectorEngine#submitAsync(java.util.UUID, RunTrigger)}, which now <em>fans out</em>
 * over the connector's enabled endpoints (each its own advisory-locked run). Per-endpoint cron
 * (the {@code ConnectorEndpoint.schedule} column) is deferred to a later lot; the in-flight
 * exclusion below is therefore still connector-keyed (a fast pre-filter — the engine's
 * per-endpoint advisory lock is the authoritative overlap guard).
 */
@ApplicationScoped
public class ConnectorScheduler {

  private static final Logger LOG = Logger.getLogger(ConnectorScheduler.class);

  private static final CronParser UNIX_PARSER =
      new CronParser(CronDefinitionBuilder.instanceDefinitionFor(CronType.UNIX));

  /**
   * Enabled, scheduled, live connectors that have NO run currently in flight, with the cron,
   * and the time its next slot counts from.
   * The in-flight exclusion is a fast pre-filter; {@code ConnectorEngine}'s per-connector advisory
   * lock is the authoritative guard against overlap. The next slot counts from the last run, or later: from when the connector
   * was given its schedule, or its tenant came back. A slot already past then is not owed (#2868, #2869).
   */
  private static final String SELECT_DUE =
      ("SELECT c.id, c.schedule, c.run_window, greatest(c.scheduled_since, "
      + "(SELECT MAX(r.started_at) FROM connector.connector_run r WHERE r.connector_id = c.id), %s) AS since "
      + "FROM connector.connector c WHERE c.enabled = true AND c.schedule IS NOT NULL AND c.deleted_at IS NULL AND %s "
      + "AND NOT EXISTS (SELECT 1 FROM connector.connector_run r2 WHERE r2.connector_id = c.id AND r2.status IN ('%s', '%s'))")
          .formatted(PausedTenants.resumed("c.tenant_id"), PausedTenants.active("c.tenant_id"),
              ConnectorRunStatus.QUEUED.sqlValue(), ConnectorRunStatus.RUNNING.sqlValue());

  @Inject @DataSource("admin") AgroalDataSource adminDs;
  @Inject ConnectorEngine engine;
  @Inject RunReaper reaper;

  @Scheduled(every = "1m", concurrentExecution = SKIP)
  void scheduledTick() {
    // Reap first: a Running row whose owner died blocks its connector in SELECT_DUE below. With
    // several replicas, a pod's crash is only noticed here, never by that pod's own restart.
    reaper.reapOnTick();
    try {
      int n = tick();
      if (n > 0) LOG.infof("ConnectorScheduler: submitted %d runs", n);
    } catch (Exception e) {
      LOG.error("ConnectorScheduler.tick() failed; will retry in 1m", e);
    }
    heldBackTooLong().forEach(LOG::warn);
  }

  /** How many ticks in a row a tenant waits for its own runs before it is said: a night's burst passes without a word. */
  static final int HELD_BACK_TICKS = 5;

  /** For how many ticks in a row each tenant has waited for its own runs. */
  private final Map<Long, Integer> heldBackFor = new HashMap<>();

  /** #2762: one line for each tenant that has just waited {@link #HELD_BACK_TICKS} ticks, once per wait: who waits, and for whom. */
  List<String> heldBackTooLong() {
    RunPlaces places = engine.scheduledRunPlaces();
    Map<Long, Integer> now = places.heldBack();
    heldBackFor.keySet().retainAll(now.keySet());
    List<String> lines = new ArrayList<>();
    now.forEach((tenant, endpoints) -> {
      if (heldBackFor.merge(tenant, 1, Integer::sum) != HELD_BACK_TICKS) return;
      lines.add(("tenant %d has waited %d minutes for its own runs: it may hold %d of this hub's %d places, and %d of its "
          + "scheduled endpoints wait. If a source went silent, cancel its run: lm run list, then lm run cancel ID")
          .formatted(tenant, HELD_BACK_TICKS, places.share(), places.total(), endpoints));
    });
    return lines;
  }

  // Exposed for tests.
  public int tick() {
    ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
    int submitted = 0;
    engine.sharePlaces();
    for (DueConnector c : listDueConnectors()) {
      if (!isCronDue(c.schedule(), c.since(), now)) continue;
      // P10: the execution window — a slot that fell outside it is SKIPPED, never queued
      // (the next in-window cron slot runs), and nothing starts while the tick is outside it.
      // Manual runs bypass this gate entirely.
      if (!slotInWindow(c.schedule(), c.window(), now) || !RunWindow.contains(c.window(), now.toLocalTime())) {
        LOG.debugf("ConnectorScheduler: connector %s due but its slot or this tick is outside window %s — skipped", c.id(), c.window());
        continue;
      }
      // #897: a fan-out still waiting for places has written no row for this slot yet, so the
      // cron check above still reads the connector as due; another fan-out would run it twice.
      if (engine.hasPendingFanOut(c.id())) {
        LOG.debugf("ConnectorScheduler: connector %s due but its previous fan-out is still waiting for a run slot", c.id());
        continue;
      }
      try {
        engine.submitAsync(c.id(), new RunTrigger.Schedule(c.schedule()));
        submitted++;
      } catch (Exception e) {
        LOG.warnf("ConnectorScheduler: failed to submit connector %s: %s", c.id(), e.getMessage());
      }
    }
    return submitted;
  }

  /**
   * A connector is due when its cron has a scheduled firing instant at or before {@code now}
   * that is strictly after the {@code reference} (its last run, or the day it was given this
   * schedule when that is later). This fires each cron slot exactly once and never back-fills missed slots.
   * An unparseable cron is logged and treated as not-due (never silently spun).
   */
  static boolean isCronDue(String cron, Instant reference, ZonedDateTime now) {
    return lastSlot(cron, now).filter(slot -> slot.toInstant().isAfter(reference)).isPresent();
  }

  /** The cron's last firing at or before {@code now}; empty when there is none or the cron is unparseable. */
  private static Optional<ZonedDateTime> lastSlot(String cron, ZonedDateTime now) {
    try {
      return ExecutionTime.forCron(UNIX_PARSER.parse(cron)).lastExecution(now);
    } catch (Exception e) {
      LOG.warnf("Invalid cron '%s', treating as not-due: %s", cron, e.getMessage());
      return Optional.empty();
    }
  }

  /**
   * #1922: whether the slot the cron last fired at, at or before {@code now}, fell inside the
   * window. A slot outside it is skipped for good: the tick that finds the window open must
   * not run it late. An unparseable cron is not due anyway ({@link #isCronDue}).
   */
  static boolean slotInWindow(String cron, String window, ZonedDateTime now) {
    return lastSlot(cron, now).map(slot -> RunWindow.contains(window, slot.toLocalTime())).orElse(true);
  }

  List<DueConnector> listDueConnectors() {
    return Jdbc.query(adminDs, "ConnectorScheduler.listDueConnectors", SELECT_DUE, ps -> {},
        rs -> new DueConnector(
            UUID.fromString(rs.getString("id")),
            rs.getString("schedule"),
            rs.getString("run_window"),
            Jdbc.instant(rs, "since")));
  }

  record DueConnector(UUID id, String schedule, String window, Instant since) {}
}

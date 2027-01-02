package io.lumnik.hub.entity;

import io.lumnik.common.error.Throwables;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * #2789: compiles again, once, the Entity views an earlier hub compiled in a form this one no longer writes
 * ({@link EntityViewCompiler#VIEW_FORM}): without it a changed rule would reach a stored Entity at its next apply only.
 *
 * <p>From the hub's start, on the scheduler, one Entity at a time. What passes (a busy view, a full pool) waits for the
 * next turn; one that cannot be compiled keeps what it has, is said in the log, and is tried again at the next start.
 * With none left, a turn is one small query. Safe on several nodes: the Entity's lock is taken, then its form read again.
 */
@ApplicationScoped
public class StoredViewUpgrade {

  private static final Logger LOG = Logger.getLogger(StoredViewUpgrade.class);

  @Inject EntityViewCompiler views;
  @Inject MetricViewCompiler metrics;

  /** After as many failures of its own an Entity is not looked at again before the next start: its sources may be large. */
  private static final int TRIES = 3;

  /**
   * How often each Entity failed for what seems its own, since this hub started. Once proves nothing: its columns are read
   * with no lock, and a run may widen one meanwhile.
   */
  private final Map<String, Integer> failures = new HashMap<>();

  @Scheduled(every = "${lumnik.entity.view-upgrade.every:1m}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void tick() {
    run();
  }

  /** How many views an earlier hub compiled and this one has not yet, those it gave up included: none keeps to a tenant by itself. */
  public int left() {
    return views.ofAnEarlierForm().size() + metrics.withoutTheirTenant().size();
  }

  /** The Entities whose view was compiled again, in name order. */
  synchronized List<String> run() {
    for (String metric : metrics.withoutTheirTenant()) {
      try {
        metrics.sayItsTenant(metric, "2s");
      } catch (RuntimeException e) {
        LOG.infof("metric %s: its view of an earlier hub is not compiled again yet (%s): the next turn tries", metric,
            Jdbc.failureText("StoredViewUpgrade", e));
      }
    }
    List<String> done = new ArrayList<>();
    for (String entity : views.ofAnEarlierForm()) {
      if (failures.getOrDefault(entity, 0) >= TRIES) continue;
      try {
        if (views.recompileEarlierForm(entity)) done.add(entity);
      } catch (RuntimeException e) {
        String why = Jdbc.failureText("StoredViewUpgrade", e);
        if (!itsOwn(e) || failures.merge(entity, 1, Integer::sum) < TRIES) {
          LOG.infof("entity %s: its view of an earlier hub is not compiled again yet (%s): the next turn tries", entity, why);
          continue;
        }
        LOG.warnf(e, "entity %s keeps the view an earlier hub compiled (%s): apply it again", entity, why);
      }
    }
    if (!done.isEmpty()) LOG.infof("entity views compiled again after the upgrade: %s", String.join(", ", done));
    return done;
  }

  /** Test seam: as at a start of the hub. */
  synchronized void forgetFailures() {
    failures.clear();
  }

  /**
   * Whether {@code e} is the definition's own, the same at the next turn: refused by the hub, or by the database for what
   * it says (a syntax, a name, a value, a feature). Anything else passes: a lock, a pool, a connection.
   */
  static boolean itsOwn(RuntimeException e) {
    if (Throwables.causeChain(e).stream().noneMatch(SQLException.class::isInstance)) return true;
    String state = Jdbc.sqlStateOf(e);
    return state != null && (state.startsWith("42") || state.startsWith("22") || state.startsWith("0A"));
  }
}

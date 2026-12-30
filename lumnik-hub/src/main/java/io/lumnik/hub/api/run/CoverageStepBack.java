package io.lumnik.hub.api.run;

import io.lumnik.common.sql.Jdbc;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.hibernate.Session;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The runs that took a source of one file back to an older export (#2840): each, with what the accepted run before it
 * on the same endpoint covered. Read from the ledger, never stored: the runs already say it.
 */
@ApplicationScoped
public class CoverageStepBack {

  private static final String SQL = "SELECT r.id, before.at FROM connector.connector_run r "
      + "JOIN connector.connector c ON c.id = r.connector_id AND c.tenant_id = r.tenant_id "
      + "AND connector.whole_file_source(c.type_id, c.config) "
      + "CROSS JOIN LATERAL (SELECT p.source_coverage_at AS at FROM connector.connector_run p "
      + "WHERE p.endpoint_id = r.endpoint_id AND p.tenant_id = r.tenant_id AND p.status IN ('Completed', 'Partial') "
      + "AND p.source_coverage_at IS NOT NULL AND p.started_at < r.started_at ORDER BY p.started_at DESC LIMIT 1) before "
      + "WHERE r.id = ANY (?) AND r.status IN ('Completed', 'Partial') AND r.source_coverage_at IS NOT NULL AND before.at > r.source_coverage_at";

  @Inject EntityManager em;

  /** By run id, of {@code runs}: what the run before covered; no entry for a run that stepped back from nothing. */
  @Transactional(Transactional.TxType.MANDATORY)
  Map<UUID, Instant> of(Collection<UUID> runs) {
    if (runs.isEmpty()) return Map.of();
    return em.unwrap(Session.class).doReturningWork(conn -> Jdbc.query(conn, "CoverageStepBack.of", SQL,
            ps -> ps.setArray(1, conn.createArrayOf("uuid", runs.toArray())),
            rs -> Map.entry(rs.getObject(1, UUID.class), Jdbc.instant(rs, 2))))
        .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }
}

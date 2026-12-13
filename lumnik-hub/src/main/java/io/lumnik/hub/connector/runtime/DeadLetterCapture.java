package io.lumnik.hub.connector.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.tenant.CurrentTenantHolder;
import io.lumnik.hub.connector.api.types.SkipReason;
import io.lumnik.hub.connector.domain.ConnectorDeadLetter;
import io.lumnik.hub.connector.repository.ConnectorDeadLetterRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;

import io.quarkus.panache.common.Parameters;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@ApplicationScoped
public class DeadLetterCapture {

  @Inject ConnectorDeadLetterRepository repo;
  @Inject ConnectorRepository connectors;
  @Inject ObjectMapper mapper;
  @Inject IngestionMetrics metrics;

  /**
   * A row of run {@code runId} of {@code connectorId}, lost: on the run's endpoint ({@code endpointId}, null when its
   * runs carry none), the stream whose trust it lowers until it is replayed or discarded (#2441).
   */
  @Transactional
  public UUID capture(UUID connectorId, UUID endpointId, UUID runId, JsonNode payload, SkipReason reason) {
    ConnectorDeadLetter dlq = new ConnectorDeadLetter();
    dlq.setTenantId(resolveTenantId(connectorId));
    dlq.setConnectorId(connectorId);
    dlq.setEndpointId(endpointId);
    dlq.setRunId(runId);
    dlq.setPayload(payload);
    dlq.setSkipReason(reason.persistedName());
    dlq.setSkipDetail(mapper.valueToTree(reason));
    dlq.setErrorMessage(reasonMessage(reason));
    repo.persist(dlq);
    // Count real losses only, aligning the metric with deadLetterCount/countByRun: benign skips
    // (Duplicate/PolicyExcluded) are not a loss. capture() itself accepts any reason (tests do exercise
    // benign ones), but the ingestion RUNTIME never routes a benign skip here today (BenignSkipNoDlqIT:
    // duplicates are skipped, not dead-lettered) — this guard keeps lumnik_dead_letters_total correct
    // even if a future path ever dead-letters a benign skip.
    if (!reason.benign()) {
      metrics.recordDeadLetter(dlq.getSkipReason());
    }
    return dlq.getId();
  }

  /** False when the entry is absent or already resolved: a resolution is recorded once (#1375). */
  @Transactional
  public boolean discard(UUID dlqId, long userId) {
    return resolve(dlqId, "DISCARDED", null, userId);
  }

  /** False when the entry is absent or already resolved: a resolution is recorded once (#1375). */
  @Transactional
  public boolean markReplayed(UUID dlqId, UUID newRunId, long userId) {
    // No replay without the run that carried the row: that is a discard (#1377).
    return resolve(dlqId, "REPLAYED", Objects.requireNonNull(newRunId, "newRunId"), userId);
  }

  // One conditional statement, not read-then-set: two concurrent closes cannot both win. A bulk
  // update skips @PreUpdate, so it stamps updatedAt itself.
  private boolean resolve(UUID dlqId, String resolution, UUID runId, long userId) {
    return repo.update("resolution = ?1, resolvedAt = ?2, updatedAt = ?2, resolvedBy = ?3, resolvedRunId = ?4"
        + " where id = ?5 and resolution is null", resolution, Instant.now(), userId, runId, dlqId) == 1;
  }

  /**
   * #2441: what a close of several entries names, of {@code tenant}: the waiting entries of {@code run} when not null
   * ({@code connector} and {@code endpoint} are then its own), else of {@code connector}, of {@code endpoint} when not
   * null. A broken mapping dead-letters every row of a run: one gesture closes them.
   */
  public record Waiting(Long tenant, UUID run, UUID connector, UUID endpoint) {}

  /**
   * #2441: the run a replay names, which carried rows again: only the entries of its own stream — its endpoint
   * ({@code endpoint}), or none for a run that carries none, never one for the other — set aside before it started.
   */
  public record Carrier(UUID run, UUID endpoint, Instant started) {}

  /** #2441: discards every entry {@code waiting} names, each recorded as {@link #discard} records one: how many. */
  @Transactional
  public int discardAll(Waiting waiting, long userId) {
    return resolveAll(waiting, "DISCARDED", null, userId);
  }

  /** #2441: marks replayed by {@code carrier} every entry {@code waiting} names that it could have carried. */
  @Transactional
  public int markAllReplayed(Waiting waiting, Carrier carrier, long userId) {
    return resolveAll(waiting, "REPLAYED", Objects.requireNonNull(carrier, "carrier"), userId);
  }

  /** {@link #resolve} over every entry still waiting that {@code w} names, and {@code carrier} carried when given. */
  private int resolveAll(Waiting w, String resolution, Carrier carrier, long userId) {
    Parameters p = Parameters.with("resolution", resolution).and("now", Instant.now()).and("by", userId)
        .and("byRun", carrier == null ? null : carrier.run()).and("tenant", w.tenant());
    StringBuilder where = new StringBuilder("tenantId = :tenant and ");
    if (w.run() != null) {
      where.append("runId = :run");
      p.and("run", w.run());
    } else {
      where.append("connectorId = :connector");
      p.and("connector", w.connector());
      if (w.endpoint() != null) {
        where.append(" and endpointId = :endpoint");
        p.and("endpoint", w.endpoint());
      }
    }
    if (carrier != null) {
      // the run's own stream, an endpoint and none never confused (as the one-entry door's sameStream)
      if (carrier.endpoint() == null) {
        where.append(" and endpointId is null");
      } else {
        where.append(" and endpointId = :carried");
        p.and("carried", carrier.endpoint());
      }
      where.append(" and capturedAt < :started");
      p.and("started", carrier.started());
    }
    return repo.update("resolution = :resolution, resolvedAt = :now, updatedAt = :now, resolvedBy = :by, "
        + "resolvedRunId = :byRun where " + where + " and resolution is null and deletedAt is null", p);
  }

  /**
   * Resolves tenant ID from the thread-local context when available (normal request path),
   * or falls back to looking up the connector's own tenantId (system / scheduler mode).
   */
  private Long resolveTenantId(UUID connectorId) {
    Long fromContext = CurrentTenantHolder.get();
    if (fromContext != null) return fromContext;
    var connector = connectors.findById(connectorId);
    if (connector == null) throw new IllegalArgumentException("Connector not found: " + connectorId);
    return connector.getTenantId();
  }

  private String reasonMessage(SkipReason r) {
    return switch (r) {
      case SkipReason.MappingFailed m    -> m.field() + ": " + m.message();
      case SkipReason.ValidationFailed v -> String.join("; ", v.violations());
      case SkipReason.WriteFailed w      -> w.entity() + ": " + w.cause();
      case SkipReason.Duplicate d        -> "duplicate key " + d.businessKey();
      case SkipReason.PolicyExcluded p   -> "excluded by policy " + p.policyName();
      case SkipReason.MalformedSource m  -> m.file() + ":" + m.line() + " — " + m.message();
    };
  }
}

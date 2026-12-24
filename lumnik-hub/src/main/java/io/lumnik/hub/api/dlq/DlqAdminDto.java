package io.lumnik.hub.api.dlq;

import io.lumnik.hub.connector.domain.ConnectorDeadLetter;
import java.time.Instant;
import java.util.UUID;

public record DlqAdminDto(
    UUID id,
    UUID connectorId,
    String connectorName,
    UUID endpointId,
    String endpointName,
    UUID runId,
    String skipReason,
    String errorMessage,
    int attempts,
    String resolution,
    UUID resolvedRunId,
    Instant resolvedAt,
    Long resolvedBy,
    Instant capturedAt,
    String payload,
    String skipDetail
) {
  /**
   * connectorName may be null (hub could not resolve it); clients fall back to the id, as for runs. endpointId is the
   * stream the entry is owed to (#2441), null on an entry from before and on a writer whose runs carry none.
   * resolvedBy is the person who closed it (#2570), null while it is open.
   */
  public static DlqAdminDto from(ConnectorDeadLetter d, String connectorName, String endpointName) {
    return new DlqAdminDto(
        d.getId(), d.getConnectorId(), connectorName, d.getEndpointId(), endpointName, d.getRunId(),
        d.getSkipReason(), d.getErrorMessage(),
        d.getAttempts(), d.getResolution(), d.getResolvedRunId(), d.getResolvedAt(), d.getResolvedBy(),
        d.getCapturedAt(),
        d.getPayload() != null ? d.getPayload().toString() : null,
        d.getSkipDetail() != null ? d.getSkipDetail().toString() : null
    );
  }
}

package io.lumnik.hub.export.run;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.lumnik.hub.export.MetricRead;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One {@code connector.export_run} row as the runs endpoints return it. Receipt fields are null
 * until {@code Completed}; {@code failureCode}/{@code failureReason} are null unless {@code Failed}.
 * {@code eventId}, {@code docKey} and {@code entrySeq} are an entry run's (#2233): its fact, and the
 * document as the ERP wrote its key; null for any other trigger. {@code metric} and {@code generation} are a metric
 * run's (#2242): the metric, and the result it read once it read one. An {@code Unchanged} run wrote nothing:
 * {@code sameAsRun} is the run whose file has the same bytes, at {@code sameAsLocation}. {@code metricsRead} is an entity
 * run's (#2288): the result of each joined metric its rows were read from; empty when it read none. {@code decisions}
 * is a run of the open decisions of its Export's Processes (#2294): it has no entity and no metric; absent otherwise.
 */
public record ExportRunView(UUID id, String export, String scope, String entity,
                            String destinationKind, ExportTrigger trigger, Long triggeredBy,
                            Instant occurrence, int attempt, UUID retryOf, ExportRunStatus status,
                            Instant startedAt, Instant endedAt, Long rowCount, Long byteCount,
                            String sha256, String location, String versionId, String etag,
                            ExportFailureCode failureCode, String failureReason, Long eventId, String docKey,
                            Long entrySeq, String metric, Long generation, UUID sameAsRun,
                            String sameAsLocation, List<MetricRead> metricsRead,
                            @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean decisions) {}

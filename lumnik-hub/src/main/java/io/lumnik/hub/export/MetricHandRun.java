package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.export.destination.FileDestinationRegistry;
import io.lumnik.hub.export.run.ExportObligations;
import io.lumnik.hub.export.run.ExportRunLedger;
import io.lumnik.hub.export.run.ExportRunner;
import io.lumnik.hub.metric.MetricReader;
import io.lumnik.hub.metric.MetricStore;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code lm export run} and {@code lm export retry} on an Export of a metric (#2242, spec 2026-12-01 §6): each reserves
 * a delivery of the metric's current result, which the drainer takes; neither runs anything itself. Refused while the
 * metric has no result, when this result was already handled at this address (the answer says where its bytes are),
 * and while a delivery already waits.
 */
@ApplicationScoped
public class MetricHandRun {

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject MetricStore metrics;
    @Inject FileDestinationRegistry destinations;

    private final ExportManifestParser parser = new ExportManifestParser();

    /**
     * Reserves a delivery of {@code row}'s metric for {@code tenant}: its id, or the refusal as a 409. A retry passes the
     * failed run and the attempts its lineage already made; a hand run passes {@code null, 0}. The Export stored now must
     * still be {@code row}, the one the caller authorised (#2394): asked first, under the share lock a removal waits on —
     * gone is a 404, removed and applied again a 409 to run again.
     */
    public Object reserve(long tenant, ExportManifestStore.Row row, UUID retryOf, int attemptsBefore) {
        String address = destinations.addressSha256(ExportRunner.destinationTemplate(parser.readTree(row.yaml())));
        return Jdbc.transaction(adminDs, "MetricHandRun.reserve", (Jdbc.TxFunction<Object>) c -> {
            switch (ExportManifestStore.standing(c, tenant, row.name(), row.id())) {
                case GONE -> { return ApiErrors.notFound("no export named '" + row.name() + "'"); }
                case CHANGED -> {
                    return ApiErrors.conflict("export '" + row.name() + "' changed while the run was starting: "
                        + "run it again");
                }
                case SUSPENDED -> {   // #2485
                    return ApiErrors.conflict(ExportUnitFit.sentence(row.name(),
                        ExportManifestStore.unitSuspended(c, tenant, row.name()).orElseThrow()));
                }
                case STORED -> { }
            }
            Optional<MetricReader.Generation> current = metrics.find(c, tenant, row.sourceMetric())
                .flatMap(m -> MetricReader.currentGeneration(c, tenant, m.name(), m.definitionVersion()));
            if (current.isEmpty()) return ApiErrors.conflict("metric " + row.sourceMetric() + " is not computed yet");
            Optional<ExportRunLedger.Handled> handled =
                ExportRunLedger.handled(c, row, address, current.get().id());
            if (handled.isPresent()) return ApiErrors.conflict("already delivered: " + handled.get().location());
            if (retryOf != null && ExportRunLedger.inFlight(c, tenant, row.name()))
                return ApiErrors.conflict("export '" + row.name() + "' has a run in flight");
            Optional<UUID> reserved = ExportObligations.reserveMetric(c, tenant, row.name(), row.id(),
                row.sourceMetric(), row.scope(), retryOf, attemptsBefore);
            return reserved.isPresent() ? reserved.get()
                : ApiErrors.conflict("a delivery of export '" + row.name() + "' is already waiting");
        });
    }

    /** What a 202 answers: the delivery to follow, and the run it retries when it is a retry. */
    public static Response accepted(UUID delivery, UUID retryOf) {
        Map<String, Object> answer = new LinkedHashMap<>(Map.of("status", "Pending", "deliveryId", delivery));
        if (retryOf != null) answer.put("retryOf", retryOf);
        return Response.accepted(answer).build();
    }
}

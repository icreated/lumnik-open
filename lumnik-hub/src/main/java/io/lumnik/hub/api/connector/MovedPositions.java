package io.lumnik.hub.api.connector;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.hub.connector.csv.CsvFileConnectorType;
import io.lumnik.hub.connector.csv.CsvFullRefresh;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorCursorEntity;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.domain.EffectiveConfig;
import io.lumnik.hub.connector.registry.ConnectorTypeRegistry;
import io.lumnik.hub.connector.repository.ConnectorCursorEntityRepository;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.runtime.CursorPlace;
import io.lumnik.hub.connector.secret.SecretRefs;
import io.lumnik.hub.json.JsonNodes;
import io.lumnik.hub.secret.SecretAudience;
import io.lumnik.hub.secret.SecretNotServedException;
import io.lumnik.hub.validator.ValidationError;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * What an apply says of the positions it leaves behind (#2832): an endpoint pointed at another source or hub table is
 * read from its start by the next run ({@link CursorPlace}), and the manifest's author is told, with what changed.
 * A connector of a type this edition does not carry is left alone: no run of it reads a position.
 */
@ApplicationScoped
public class MovedPositions {

    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject ConnectorCursorEntityRepository cursors;
    @Inject ConnectorTypeRegistry types;
    @Inject SecretRefs secrets;

    /** Where the stored position of each endpoint belongs, before this apply: only the endpoints that hold one. */
    Map<UUID, JsonNode> before(long tenant, String name) {
        Map<UUID, JsonNode> places = new HashMap<>();
        connectors.byAddressForUpdate(tenant, name).filter(c -> types.carries(c.getTypeId())).ifPresent(c -> {
            // read once for the connector: a jdbc one may hold hundreds of tables
            Map<UUID, ConnectorCursorEntity> stored = cursors.<ConnectorCursorEntity>list("connectorId", c.getId()).stream()
                .collect(Collectors.toMap(ConnectorCursorEntity::getEndpointId, Function.identity()));
            if (stored.isEmpty()) return;
            for (ConnectorEndpoint ep : endpoints.listAllByConnector(c.getId())) {
                ConnectorCursorEntity cursor = stored.get(ep.getId());
                if (cursor == null) continue;
                places.put(ep.getId(), JsonNodes.absent(cursor.getPlace()) ? kept(c, ep) : cursor.getPlace());
            }
        });
        return places;
    }

    /** Before a door that applies no manifest changes {@code c}: the positions that name no place are given theirs. */
    void keep(Connector c) {
        if (!types.carries(c.getTypeId())) return;
        cursors.<ConnectorCursorEntity>list("connectorId = ?1 and place is null", c.getId())
            .forEach(cursor -> kept(c, endpoints.findById(cursor.getEndpointId())));
    }

    /**
     * The place of a position stored before #2832, which names none: it is given its own, so that the next run sees the
     * difference. Straight in the table, its version untouched: a run may be storing its next position on the same row.
     */
    private JsonNode kept(Connector c, ConnectorEndpoint ep) {
        JsonNode place = placeOf(c, ep);
        cursors.getEntityManager().createNativeQuery("UPDATE connector.connector_cursor SET place = CAST(:place AS jsonb) "
                + "WHERE endpoint_id = :endpoint AND place IS NULL")
            .setParameter("place", place.toString()).setParameter("endpoint", ep.getId()).executeUpdate();
        return place;
    }

    /** One warning per endpoint whose stored position this apply left behind. */
    List<ValidationError> since(Map<UUID, JsonNode> before, UUID connectorId) {
        if (before.isEmpty()) return List.of();
        Connector c = connectors.findById(connectorId);
        List<ValidationError> warnings = new ArrayList<>();
        for (ConnectorEndpoint ep : endpoints.listAllByConnector(connectorId)) {
            if (!before.containsKey(ep.getId())) continue;
            List<String> moved = CursorPlace.moved(before.get(ep.getId()), placeOf(c, ep));
            if (!moved.isEmpty()) warnings.add(warning(c, ep, moved));
        }
        return warnings;
    }

    /** As the run reads it, its secrets included; one the connector is not served is a null, and the run refuses. */
    private JsonNode placeOf(Connector c, ConnectorEndpoint ep) {
        return SecretAudience.get(c.getTags(), () ->
            CursorPlace.of(types.find(c.getTypeId()), EffectiveConfig.of(c, ep), ep.getMethod(), ep.getPath(), secret -> {
                try {
                    return secrets.lookup(secret);
                } catch (SecretNotServedException refused) {
                    return null;
                }
            }));
    }

    private static ValidationError warning(Connector c, ConnectorEndpoint ep, List<String> moved) {
        boolean replaced = CsvFileConnectorType.TYPE_ID.equals(c.getTypeId()) && CsvFullRefresh.isFullRefresh(EffectiveConfig.of(c, ep));
        return new ValidationError("spec", ValidationError.Severity.WARNING,
            "endpoint " + ep.getName() + ": " + String.join(", ", moved) + " changed since the last run — the next run reads "
                + "the source from its start, " + (replaced
                    ? "and removes the rows its file does not hold, or is refused by refresh.max_removed"
                    : "and the rows already in the hub table stay"),
            List.of("To start from an empty table instead: lm connector delete " + c.getName() + ", then apply again"));
    }
}

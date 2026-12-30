package io.lumnik.hub.api.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.common.text.Text;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.ApplyScopeBoundary;
import io.lumnik.hub.api.connector.handler.ApplyResult;
import io.lumnik.hub.api.connector.handler.ApplyUpsert;
import io.lumnik.hub.api.connector.handler.ConnectorApplyHandler;
import io.lumnik.hub.ask.SchemaCardRefresher;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.connector.delivery.DeliveryObservations;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.manifest.HubYaml;
import io.lumnik.hub.manifest.ManifestSurface;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.unit.UnitsStore;
import io.lumnik.hub.validator.ConnectorValidationService;
import io.lumnik.hub.validator.ValidationError;
import io.lumnik.hub.validator.ValidationResult;
import io.lumnik.hub.validator.VersionDependentNumbers;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

@CallerBound
@Path("/api/platform/connectors")
@Produces(MediaType.APPLICATION_JSON)
public class ConnectorApplyResource {

    private static final YAMLMapper YAML = HubYaml.mapper();   // no managed YAML mapper exists
    @Inject ObjectMapper json;   // the Quarkus-managed one: one JSON behavior app-wide
    private static final String METADATA = "metadata";
    private static final String TENANT = "tenant";

    @Inject ConnectorValidationService validationService;
    @Inject UnitsStore units;   // a hook's unit, read as the tenant's runs read cells (#2547 review)
    @Inject Instance<ConnectorApplyHandler> handlers;
    @Inject ConnectorRepository connectors;
    @Inject SchemaCardRefresher cardRefresher;
    @Inject AuditRecorder audit;
    @Inject MovedPositions positions;
    @Inject DeliveryObservations deliveries;   // #2274: an expected delivery follows the connector's lifecycle

    @POST
    @Path("/apply")
    @Consumes({"application/yaml", "text/yaml", MediaType.APPLICATION_JSON})
    @Transactional
    public Response apply(String body) throws Exception {
        long tenant = RequireTenant.current();
        if (Text.blank(body)) {
            return ApiErrors.badRequest("empty body");
        }
        JsonNode doc = ApiErrors.orBadRequest(
            () -> ManifestSurface.readTree(body.trim().startsWith("{") ? json : YAML, body, "Connector"));

        // metadata.tenant may still be declared (documented) but can no longer CHOOSE the
        // tenant: it must match the authenticated one — never a silent cross-tenant apply.
        if (doc.path(METADATA).has(TENANT)
                && doc.path(METADATA).path(TENANT).asLong() != tenant) {
            return ApiErrors.badRequest(
                "manifest metadata.tenant (" + doc.path(METADATA).path(TENANT).asLong()
                    + ") does not match the authenticated tenant (" + tenant + ")");
        }

        // A WRITE door asks allowsAll, not allowsAny — the same gate EntityApplyResource has, on the
        // door that had none. Reads accept an overlap; publishing into a list you only partly hold
        // widens the scopes you do not, and a scopeless connector is not a bound user's to create:
        // they could never see it. Before validation, so a refused caller learns nothing else.
        if (!ScopeGrants.allowsAll(ApplyUpsert.scopes(doc.path(METADATA)))) {
            return ApiErrors.scopeNotGranted();
        }

        // …and the NAME is the other half of the address. ApplyUpsert.connector finds this tenant's
        // connector by (tenantId, name) and overwrites its tags, schedule, window and endpoints, so
        // a caller who holds every scope they DECLARE can still take over a connector that lives in
        // scopes they do not — or narrow it out of one by re-applying a subset. Same words as the
        // check above, and before validation for the same reason (#509).
        var storedScopes = connectors.lockedScopesOf(tenant, doc.path(METADATA).path("name").asText());
        ApplyScopeBoundary.refuseUnlessCallerHolds(storedScopes);

        // a value the hub today, the hub on Jackson 3 and lm read apart, refused at its key as a validation error
        // (#2594, #2615)
        ValidationResult vr = VersionDependentNumbers.judged(
            validationService.validate(doc, () -> units.vocabulary(ManifestOwner.of(tenant))), body);
        if (!vr.isValid()) return Response.status(400).entity(vr).build();

        String kind = doc.path(METADATA).path("connector_type").asText();
        ConnectorApplyHandler handler = findHandler(kind);
        if (handler == null) {
            return ApiErrors.badRequest("no apply handler for kind: " + kind);
        }

        Map<UUID, JsonNode> places = positions.before(tenant, doc.path(METADATA).path("name").asText());
        ApplyResult result = handler.apply(doc, tenant);
        List<ValidationError> moved = positions.since(places, result.connectorId());
        deliveries.reconcileAfterCommit(tenant, result.connectorId());
        // A re-apply that moves the connector moves its tables between cards once committed (#1194).
        storedScopes.ifPresent(before -> cardRefresher.afterRetag(tenant, before, ApplyUpsert.scopes(doc.path(METADATA))));
        audit.recordAfterCommit("Connector", result.connectorId().toString(), "APPLY", Map.of(
            "via", "manifest",
            "name", result.name(),
            "type", kind,
            "tags", ApplyUpsert.scopes(doc.path(METADATA)),
            "manifest_sha256", AuditRecorder.sha256(body)));
        // The advisories the validator produced above ride the success body: on this path they
        // have no other way out, and the one they warn about most — no scopes, so nothing the
        // connector ingests is askable in any scope — is silent everywhere else (#531).
        return Response.ok(result.withWarnings(
            Stream.of(result.warnings(), moved, vr.warnings()).flatMap(List::stream).toList())).build();
    }

    private ConnectorApplyHandler findHandler(String kind) {
        for (ConnectorApplyHandler h : handlers) {
            if (h.kind().equals(kind)) return h;
        }
        return null;
    }
}

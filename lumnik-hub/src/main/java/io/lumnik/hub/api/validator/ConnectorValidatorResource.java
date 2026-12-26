package io.lumnik.hub.api.validator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.manifest.HubYaml;
import io.lumnik.hub.manifest.ManifestSurface;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.unit.UnitsStore;
import io.lumnik.hub.validator.*;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.*;

@CallerBound
@Path("/api/platform/validator")
public class ConnectorValidatorResource {

    /** The apply door's reader (#1489): SnakeYAML read YAML 1.1, so validate and apply could disagree. */
    private static final YAMLMapper YAML = HubYaml.mapper();

    @Inject ConnectorValidationService service;
    @Inject UnitsStore units;
    @Inject ObjectMapper json;

    @POST
    @Path("/validate")
    @Consumes({ MediaType.APPLICATION_JSON, "application/yaml", "application/x-yaml", "text/yaml" })
    @Produces(MediaType.APPLICATION_JSON)
    public Response validate(String body, @HeaderParam("Content-Type") String contentType) {
        JsonNode manifest;
        try {
            manifest = ManifestSurface.readTree(
                contentType != null && contentType.toLowerCase(Locale.ROOT).contains("yaml") ? YAML : json,   // a media type has no case
                body, "Connector");
        } catch (IllegalArgumentException e) {
            // the apply door's refusal, by its kind and line, never the parser's text, which quotes the body (#2675)
            return Response.ok(new ValidationResult(
                List.of(new ValidationError("$", ValidationError.Severity.ERROR, e.getMessage(), List.of())),
                List.of())).build();
        }
        // a unit a hook names, read in the tenant's units as the apply door reads it (#2547 review); a number the
        // apply door refuses, at its key (#2594)
        return Response.ok(VersionDependentNumbers.judged(service.validate(manifest,
            () -> units.vocabulary(ManifestOwner.of(RequireTenant.current()))), body)).build();
    }

    @GET
    @Path("/describe/{kind}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response describe(@PathParam("kind") String kind) {
        return service.configDefFor(kind)
            .map(def -> Response.ok(ConfigDefSerializer.toJson(def)).build())
            .orElseGet(() -> ApiErrors.status(404,
                "unknown connector type: " + kind, "available", service.availableKinds()).build());
    }
}

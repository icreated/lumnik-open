package io.lumnik.hub.view;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.common.text.Text;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.unit.DisplayUnits;
import io.lumnik.hub.unit.ReadUnits;
import io.lumnik.hub.unit.UnitsManifest;
import io.lumnik.hub.unit.UnitsStore;
import io.quarkus.agroal.DataSource;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Renders the drill-down detail of one kind:View record, addressed by its first declared column
 * (the k9s identity), with the fused-entity `_conflicts` ledger first-class. Tenant from the auth
 * context only. 404 when no record matches; 400 when the first column is not unique.
 */
@CallerBound
@Path("/api/views")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_user")
public class ViewDetailResource {

    @Inject SchemaCardStore cards;
    @Inject ViewDetailReader reader;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityRegistry registry;
    @Inject UnitsStore units;

    private final ViewManifestParser parser = new ViewManifestParser();
    private final ViewResolver resolver = new ViewResolver();

    /**
     * One field of the record: its value as stored and (#2523) the unit it is stored in — for a unit read per row, its
     * row's — and its figure in the unit the tenant's display shows it in when the display moves it.
     */
    public record Field(String name, String label, Object value,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String unit,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Displayed display) {}

    /** A field's figure in the unit the tenant's display shows it in. */
    public record Displayed(Object value, String unit) {}
    public record DetailResponse(String title, String key, List<Field> fields,
                                 boolean conflictLedger, List<ConflictLedger.Conflict> conflicts) {}

    @POST
    @Path("/detail")
    @Consumes({"application/yaml", "text/yaml", MediaType.APPLICATION_JSON})
    @Transactional
    public Response detail(@QueryParam("key") String key, String body) {
        long tenant = RequireTenant.current();

        if (Text.blank(key)) {
            return ApiErrors.badRequest("the 'key' query param is required");
        }

        ViewManifest manifest = ApiErrors.orBadRequest(() -> parser.parse(body));

        if (!ScopeGrants.allows(manifest.scope())) {
            return ApiErrors.scopeNotGranted();
        }

        Optional<SchemaCard> card = cards.load(tenant, manifest.scope());
        if (card.isEmpty()) {
            return ApiErrors.notFound("no schema for scope '" + manifest.scope() + "' — run discovery first");
        }

        ResolvedView rv = ApiErrors.orBadRequest(() -> resolver.resolve(manifest, card.get()));

        String firstCol = rv.columns().get(0).name();
        ViewDetailReader.DetailRead read = ApiErrors.orBadRequest(() -> reader.read(tenant, rv, key));
        if (read.rows().isEmpty()) {
            return ApiErrors.notFound("no record where " + firstCol + "=" + key);
        }
        if (read.rows().size() > 1) {
            return ApiErrors.badRequest("ambiguous: " + firstCol + " is not unique — 2+ records match " + key);
        }

        ViewDetailReader.DetailRow row = read.rows().get(0);
        Map<String, Object> values = new LinkedHashMap<>();
        for (int i = 0; i < rv.columns().size(); i++) values.put(rv.columns().get(i).name(), rv.wire(row.values().get(i)));
        ReadUnits held = ViewUnits.of(adminDs, registry, tenant, rv);
        UnitsManifest.Display tenants = held.moving().isEmpty() ? UnitsManifest.DEFAULT : units.display(tenant);
        DisplayUnits.Row shown = !tenants.moves() ? null : DisplayUnits.row(values, held.moving(), held.levels(),
            tenants, units.vocabulary(held.owner())).orElse(null);   // its source's owner's units (#2542)
        List<Field> fields = new ArrayList<>();
        for (ResolvedView.Column col : rv.columns()) {
            String name = col.name();
            Displayed display = shown == null || !shown.values().containsKey(name) ? null
                : new Displayed(shown.values().get(name), shown.units().get(name));
            fields.add(new Field(name, col.label(), values.get(name), DisplayUnits.stored(held.declared().get(name), values),
                display));
        }
        List<ConflictLedger.Conflict> conflicts = read.ledgerPresent()
            ? ConflictLedger.parse(row.conflictsJson(), rv) : List.of();

        return Response.ok(new DetailResponse(rv.title(), key, fields, read.ledgerPresent(), conflicts)).build();
    }
}

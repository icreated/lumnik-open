package io.lumnik.hub.view;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.common.text.Text;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.extraction.spi.ask.DataAsOfHeldBy;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.ask.LeakGuard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.ask.ScopeFreshness;
import io.lumnik.hub.ask.ScopeFreshness.Shown;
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

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Renders a kind:View: parse the manifest, resolve it against the scope's SchemaCard (honesty —
 * an unknown column is refused), read the rows read-only under the caller's tenant. The first
 * per-scope app surface. Tenant comes only from the auth context (never a client header).
 */
@CallerBound
@Path("/api/views")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_user")
public class ViewRenderResource {

    @Inject SchemaCardStore cards;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityRegistry registry;
    @Inject UnitsStore units;
    @Inject ViewDataReader reader;
    @Inject ViewCursors cursors;

    @Inject ScopeFreshness freshness;

    private final ViewManifestParser parser = new ViewManifestParser();
    private final ViewResolver resolver = new ViewResolver();

    /**
     * {@code truncated} stays the honest "more rows exist than shown" (the 1 000-row cut, or the
     * end of a page); {@code hasMore} says the same for the paged contract, and {@code nextCursor}
     * (null on the last page and on an unpaged read) is the opaque token that continues it.
     * {@code dataAsOfHeldBy} (#2400) names the source holding {@code dataAsOf} for a caller who may read it
     * ({@link HeldByNames}); absent otherwise.
     */
    public record RenderResponse(String title, List<ResolvedView.Column> columns,
                                 List<Map<String,Object>> rows, boolean truncated, String dataAsOf,
                                 @JsonInclude(JsonInclude.Include.NON_NULL) DataAsOfHeldBy dataAsOfHeldBy,
                                 boolean hasMore, String nextCursor,
                                 @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ViewLink> links,
                                 @JsonInclude(JsonInclude.Include.NON_NULL) MapPlacement.Summary map) {}

    @POST
    @Path("/render")
    @Consumes({"application/yaml", "text/yaml", MediaType.APPLICATION_JSON})
    @Transactional
    public Response render(@QueryParam("filter") List<String> filters,
                           @QueryParam("pageSize") Integer pageSize,
                           @QueryParam("cursor") String cursor, String body) {
        long tenant = RequireTenant.current();

        ViewManifest manifest = ApiErrors.orBadRequest(() -> parser.parse(body));

        if (!ScopeGrants.allows(manifest.scope())) {
            return ApiErrors.scopeNotGranted();
        }

        Optional<SchemaCard> card = cards.load(tenant, manifest.scope());
        if (card.isEmpty()) {
            return ApiErrors.notFound("no schema for scope '" + manifest.scope() + "' — run discovery first");
        }

        ResolvedView rv = ApiErrors.orBadRequest(() -> resolver.resolve(manifest, card.get()));
        List<ViewFilter> viewFilters = ApiErrors.orBadRequest(() -> {
            SchemaCard.Table table = card.get().tables().stream()
                    .filter(t -> t.name().equals(rv.table())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException(
                        "resolved table '" + rv.table() + "' is not in the scope's schema"));
            return ViewFilter.resolveAll(filters, rv, table);
        });

        // #2146, #2343: dated by what the writers of the view's table attest; #2400: with the source holding it.
        // one read, as before: the probe that dates the page reads what judges the source holding it
        Shown dated = freshness.shown(tenant, List.of(LeakGuard.withSchema(rv.table())), new TreeMap<>()).orElse(null);
        boolean paged = pageSize != null || Text.present(cursor);
        if (!paged) {
            ViewDataReader.ReadResult read = ApiErrors.orBadRequest(() -> reader.read(tenant, rv, viewFilters));
            return respond(tenant, manifest, rv, read.rows(), read.spots(), read.truncated(), dated, null);
        }

        SealedPage sealed = ApiErrors.orBadRequest(() -> readPage(tenant, manifest, rv, viewFilters, pageSize, cursor));
        ViewDataReader.PageResult page = sealed.page();
        return respond(tenant, manifest, rv, page.rows(), page.spots(), page.hasMore(), dated, sealed.next());
    }

    /**
     * The rows as served — wired, each with its place when the view draws a map, and (#2523) under
     * {@link DisplayUnits#DISPLAY} the figures the tenant's display moves — and the answer around them, each column with
     * the unit it is stored in.
     */
    private Response respond(long tenant, ViewManifest manifest, ResolvedView rv, List<Map<String, Object>> rows,
                             List<MapPlacement.Spot> spots, boolean more, Shown asOf, String next) {
        wired(rv, rows);
        ReadUnits held = ViewUnits.of(adminDs, registry, tenant, rv);
        Map<String, String> moving = held.moving();
        UnitsManifest.Display display = moving.isEmpty() ? UnitsManifest.DEFAULT : units.display(tenant);
        if (display.moves()) {
            Vocabulary written = units.vocabulary(held.owner());   // its source's owner's (#2542)
            for (Map<String, Object> row : rows)
                DisplayUnits.row(row, moving, held.levels(), display, written)
                    .ifPresent(shown -> row.put(DisplayUnits.DISPLAY, shown));
        }
        MapPlacement.Summary map = MapPlacement.attach(manifest.mapPoint(), rv, rows, spots);
        return Response.ok(new RenderResponse(rv.title(), rv.withUnits(held.declared()).columns(), rows, more,
            asOf == null ? null : asOf.at().toString(), asOf == null ? null : asOf.heldBy(), more,
            next, manifest.links(), map)).build();
    }

    /** The rows as JSON writes them ({@link ResolvedView#wire}). The reader keeps the JDBC types; text is the wire's business. */
    private static List<Map<String, Object>> wired(ResolvedView rv, List<Map<String, Object>> rows) {
        rows.forEach(r -> r.replaceAll((column, v) -> rv.wire(v)));
        return rows;
    }

    /** One page and the sealed cursor to the next one, null on the last page. */
    private record SealedPage(ViewDataReader.PageResult page, String next) {}

    private SealedPage readPage(long tenant, ViewManifest manifest, ResolvedView rv, List<ViewFilter> viewFilters,
                                Integer pageSize, String cursor) {
        int size = ViewPageContract.resolvePageSize(pageSize);
        boolean hasId = ViewPageContract.relationHasId(rv.table());
        String binding = ViewPageContract.binding(tenant, manifest.scope(), manifest.name(), rv,
            ViewPageContract.orderKey(rv, hasId), viewFilters, size);
        ViewCursor.Boundary after = Text.blank(cursor) ? null : cursors.open(binding, cursor);
        ViewDataReader.PageResult page = reader.readPage(tenant, rv, viewFilters, hasId, new ViewDataReader.Page(size, after));
        return new SealedPage(page, page.next() == null ? null : cursors.seal(binding, page.next()));
    }
}

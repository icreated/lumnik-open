package io.lumnik.identity.tenant;

import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.TenantWide;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.common.tenant.CurrentTenantHolder;
import io.lumnik.identity.IdentityErrors;
import io.lumnik.identity.Require;
import io.quarkus.panache.common.Sort;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.validation.Valid;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.hibernate.Session;

import java.util.List;

@TenantWide
@CallerBound
@Path("/api/tenants")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Tenants")
@RequiresPermission("lm_superadmin")
public class TenantResource {

    @Inject
    TenantRepository tenants;

    @GET
    @Operation(summary = "List the active tenants; with all=true, the deactivated ones too")
    public List<TenantDto> listAll(@QueryParam("all") @DefaultValue("false") boolean all) {
        return (all ? tenants.listAll(Sort.by("name")) : tenants.listActive()).stream().map(TenantDto::from).toList();
    }

    @GET
    @Path("/{id}")
    @Operation(summary = "Get tenant by ID")
    public TenantDto findById(@PathParam("id") Long id) {
        Tenant t = requireTenant(id);
        return TenantDto.from(t);
    }

    @POST
    @Transactional
    @Operation(summary = "Create a new tenant")
    public Response create(@Valid TenantCommands.Create cmd) {
        // #1991: to the commit, so no deployment-wide write runs on a count taken before this tenant
        tenants.getEntityManager().unwrap(Session.class)
            .doWork(c -> Jdbc.advisoryXactLock(c, "TenantResource.create", Tenant.CREATION_LOCK));
        tenants.holderOfCode(cmd.code()).ifPresent(holder -> {
            throw IdentityErrors.conflict(
                "tenant code " + holder.getCode() + " is already held by tenant " + holder.getId());
        });

        Tenant t = new Tenant(cmd.code(), cmd.name());
        t.setDescription(cmd.description());
        tenants.persist(t);

        return Response.created(UriBuilder.fromResource(TenantResource.class)
                .path("/{id}").build(t.getId()))
            .entity(TenantDto.from(t))
            .build();
    }

    @PUT
    @Path("/{id}")
    @Transactional
    @Operation(summary = "Update tenant name and description")
    public TenantDto update(@PathParam("id") Long id, @Valid TenantCommands.Update cmd) {
        Tenant t = requireTenant(id);
        t.setName(cmd.name());
        t.setDescription(cmd.description());
        return TenantDto.from(t);
    }

    /**
     * Pauses a tenant (#2869, decided with Sergey): nothing is deleted, its search indexes included, so
     * {@link #reactivate} gives it back as it was.
     */
    @DELETE
    @Path("/{id}")
    @Transactional
    @Operation(summary = "Deactivate a tenant: pause it (its data, its configuration and what waits are kept)")
    public Response deactivate(@PathParam("id") Long id) {
        Tenant t = requireTenant(id);
        // nobody could reactivate it: the only callers of this door would be refused with it
        if (id == Tenant.HUBADMIN || id.equals(CurrentTenantHolder.get())) {
            throw IdentityErrors.conflict("tenant " + id + " operates this hub: it cannot be deactivated");
        }
        t.pause();
        return Response.noContent().build();
    }

    @POST
    @Path("/{id}/reactivate")
    @Transactional
    @Consumes(MediaType.WILDCARD)
    @Operation(summary = "Reactivate a tenant: what waited leaves, in order")
    public TenantDto reactivate(@PathParam("id") Long id) {
        Tenant t = requireTenant(id);
        t.resume();
        return TenantDto.from(t);
    }

    private Tenant requireTenant(Long id) {
        return Require.found(tenants, id, "Tenant");
    }
}

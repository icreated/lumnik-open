package io.lumnik.hub.process;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.ApplyDoorSupport;
import io.lumnik.hub.api.ApplyScopeBoundary;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.UnreadableEntityException;
import io.lumnik.hub.process.MetricProcessFit.Fits;
import io.lumnik.hub.process.MetricProcessFit.Unfit;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.process.ProcessManifestStore.Watching;
import io.lumnik.hub.process.watch.ProcessWatchStore;
import io.lumnik.hub.process.watch.WatchTransition.Watch;
import io.lumnik.hub.sql.ManagedIndex.Spec;
import io.lumnik.hub.tenant.RequireTenant;
import io.quarkus.agroal.DataSource;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Applies a kind:Process (notify) manifest: structural parse, then the honesty line at apply
 * time — the trigger table must be in the scope's SchemaCard <em>and able to fire</em>, and every
 * when-condition must be satisfiable (column exists; = value in the declared domain). A process
 * can never be declared on a condition that can never be true. Tenant from the auth context only.
 */
@Path("/api/processes")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_admin")
public class ProcessApplyResource {

    @Inject SchemaCardStore cards;
    @Inject ProcessManifestStore store;
    @Inject AuditRecorder audit;
    @Inject MatchIndexes matchIndexes;
    @Inject DynamicTableRegistry tables;
    @Inject MetricProcessFit fit;
    @Inject MetricWatchEvaluator evaluator;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** {@code event_outbox.source} is VARCHAR(120) and holds {@code process:<name>}. */
    static final int MAX_NAME_LENGTH = 120 - "process:".length();

    private final ProcessManifestParser parser = new ProcessManifestParser();

    /** {@code table} for a Process on landed rows, {@code metric} for one on a metric (#2212): one of the two. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApplyResult(String name, String table, String metric, String emit,
                              @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> warnings) {
        public ApplyResult(String name, String table, String emit) {
            this(name, table, null, emit, List.of());
        }
    }

    /**
     * One Process as listed. A Process on a metric carries the metric it watches, its watch's {@code state}
     * ({@code unknown}, {@code observing}, {@code suspended}) and, suspended, the {@code reason}; one on rows carries its
     * table and none of the three.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProcessInfo(String name, String table, String metric, String emit, boolean enabled, String state,
                              String reason) {}

    private static final Logger LOG = Logger.getLogger(ProcessApplyResource.class);

    @POST
    @Path("/apply")
    @Consumes({"application/yaml", "text/yaml", MediaType.APPLICATION_JSON})
    @Transactional
    public Response apply(String body) {
        long tenant = RequireTenant.current();

        JsonNode root = ApiErrors.orBadRequest(() -> parser.readTree(body));
        ProcessManifest m = ApiErrors.orBadRequest(() -> parser.parse(root));
        if (m.name().length() > MAX_NAME_LENGTH) {
            return ApiErrors.badRequest("metadata.name is at most " + MAX_NAME_LENGTH + " characters: a decision's source,"
                + " 'process:' and the name, must fit the outbox's 120 — " + m.name().length() + " given");
        }

        // C3: a key the parser does not honor used to be accepted and stored in silence — a
        // misspelled `mesage:` would have cost the decision its text with no word said.
        List<String> unknown = parser.unknownKeys(root);
        Optional<Response> unknownRefusal =
            ApplyDoorSupport.refuseUnknownKeys("Process", unknown, ProcessManifestParser.honoredSurface());
        if (unknownRefusal.isPresent()) return unknownRefusal.get();

        // May this user declare into that scope at all? BEFORE the card lookup: a 404 naming the
        // scope would otherwise tell a bound admin which scopes exist. Same order, same words as
        // ViewApplyResource — one boundary, not one per kind.
        if (!ScopeGrants.allows(m.scope())) {
            return ApiErrors.scopeNotGranted();
        }

        // …and the NAME is the other half of the address. The upsert below conflicts on
        // (tenant_id, name) and sets scope = EXCLUDED.scope, so declaring into a scope you hold
        // under a name that belongs to one you do not would re-home that process and delete its
        // text. Same words as the check above, so the two refusals are indistinguishable (#509).
        //
        // ORDERED — read, then write — which a race can jump; the store re-asks atomically and
        // refuseUnlessApplied below is that second answer. This earlier one is kept because it
        // refuses BEFORE the 404 further down names a scope, and a caller refused for the NAME must
        // not read which scopes exist on the way out (#582).
        ApplyScopeBoundary.refuseUnlessCallerHoldsScope(store.findScope(tenant, m.name()));

        if (m.onMetric() != null) return applyOnMetric(tenant, m, body);

        Optional<SchemaCard> card = cards.load(tenant, m.scope());
        if (card.isEmpty()) {
            return ApiErrors.notFound("no schema for scope '" + m.scope() + "' — run discovery first");
        }
        SchemaCard.Table table = card.get().tables().stream()
                .filter(t -> t.name().equals(m.onTable())).findFirst().orElse(null);
        if (table == null) {
            return ApiErrors.badRequest(
                "spec.on.table '" + m.onTable() + "' is not in the '" + m.scope() + "' scope");
        }
        String cannotFire = cannotFire(tenant, m.onTable());
        if (cannotFire != null) {
            return ApiErrors.badRequest(cannotFire);
        }
        EntityManifest entity = matchIndexes.storedEntity(tenant, m.onTable()).orElse(null);
        List<Spec> wantedIndexes = entity == null ? List.of() : matchIndexes.wanted(entity);
        Optional<String> unindexable = matchIndexes.refusal(wantedIndexes)
            .or(() -> matchIndexes.reverseRefusal(entity == null ? List.of() : matchIndexes.reverse(entity)));
        if (unindexable.isPresent()) return ApiErrors.badRequest(unindexable.get());
        ApiErrors.checkOrBadRequest(() -> {
            ProcessConditionResolver.resolve(m.when(), table);
            ProcessConditionResolver.validateMessage(m.emitMessage(), table);
            ProcessConditionResolver.validateFields(m.emitFields(), table);
            ProcessConditionResolver.validateKey(m.emitKey(), table);
        });

        // granted().orElse(null) — empty Optional means unscoped, i.e. every scope. The write's own
        // answer goes straight into the void guard, so it cannot be had and dropped.
        ApplyScopeBoundary.refuseUnlessApplied(
            store.upsert(tenant, m, body, ScopeGrants.granted().orElse(null)));
        // a Process that watched a metric and now reads rows keeps no watch: back on a metric, it starts afresh (#2212)
        Jdbc.transaction(adminDs, "ProcessApplyResource.dropWatch", c -> {
            ProcessWatchStore.drop(c, tenant, store.idOf(c, tenant, m.name()));
        });
        // The store writes raw JDBC, so nothing else records the apply (#1234).
        audit.record("Process", m.name(), "APPLY", Map.of(
            "scope", m.scope(), "table", m.onTable(), "manifest_sha256", AuditRecorder.sha256(body)));
        List<String> warnings = entity == null ? List.of() : matchIndexes.pendingAndBuild(entity, wantedIndexes);
        return Response.ok(new ApplyResult(m.name(), m.onTable(), null, m.emitType(), warnings)).build();
    }

    /**
     * A Process on a metric (#2212, spec §6, §8). In one transaction: the fit (an unfit Process is refused and nothing
     * is stored), the scope-guarded write, and the baseline on the generation available now, with the recheck obligation
     * that covers a publish this snapshot did not see. The recheck runs once that transaction has committed; a failure
     * there is the sweep's, never the caller's. The publish lock is never taken.
     */
    private Response applyOnMetric(long tenant, ProcessManifest m, String body) {
        StoredProcess p = ProcessManifestStore.stored(m, true);
        // the id of a Process whose watch starts again and owes its recheck; null when an identical re-apply kept it
        UUID recheck = Jdbc.transaction(adminDs, "ProcessApplyResource.applyOnMetric", c -> switch (
            fit.check(c, tenant, p, ScopeGrants::allows)) {
            case Unfit u -> throw new WebApplicationException(ApiErrors.badRequest(u.reason()));
            case Fits fits -> {
                ApplyScopeBoundary.refuseUnlessApplied(
                    store.upsert(c, tenant, m, body, ScopeGrants.granted().orElse(null)));
                UUID id = store.idOf(c, tenant, m.name());
                yield evaluator.reset(c, tenant, new Watching(id, p), fits, null) ? id : null;
            }
        });
        audit.record("Process", m.name(), "APPLY", Map.of(
            "scope", m.scope(), "metric", m.onMetric(), "manifest_sha256", AuditRecorder.sha256(body)));
        if (recheck != null) recheck(tenant, recheck, m.name());
        return Response.ok(new ApplyResult(m.name(), null, m.onMetric(), m.emitType(), List.of())).build();
    }

    /** The recheck after a door's commit (spec §8): for latency only, the obligation it ends is the sweep's net. */
    private void recheck(long tenant, UUID id, String name) {
        try {
            evaluator.evaluate(tenant, id);
        } catch (RuntimeException e) {
            LOG.warnf(e, "the recheck of process '%s' failed — its obligation waits for the sweep", name);
        }
    }

    /**
     * Enables a Process on a metric: what happened while it was off was not observed, so it starts again from a new
     * silent baseline, with its recheck (spec §12). One that no longer fits is enabled all the same: what it saw before
     * is forgotten, and its recheck suspends it with the reason. One already enabled is left as it is: a new baseline
     * would swallow an entry not yet evaluated.
     */
    private void enableOnMetric(long tenant, String name) {
        UUID id = Jdbc.transaction(adminDs, "ProcessApplyResource.enableOnMetric", c -> {
            UUID process = store.idOf(c, tenant, name);
            Watching w = store.findWatching(c, tenant, process).orElseThrow();
            if (w.process().enabled()) return null;
            store.setEnabled(c, tenant, name, true);
            switch (fit.check(c, tenant, w.process())) {
                case Fits fits -> evaluator.reset(c, tenant, w, fits, ENABLED_AGAIN);
                case Unfit u -> evaluator.forget(c, tenant, w, ENABLED_AGAIN);
            }
            return process;
        });
        if (id != null) recheck(tenant, id, name);
    }

    /** What a baseline taken at an enable says caused it. */
    private static final String ENABLED_AGAIN = "the process was enabled again";

    /**
     * Why this trigger cannot fire, or null when it can. Being in the scope's card is not enough: a card also
     * advertises the {@code connector.v_} entity views {@code EntityViewCompiler} compiles, and no row is ever written
     * INTO a view — {@code data.row.changed} is staged by the row writers, on the {@code connector.t_*} tables and the
     * hybrid tables (usually {@code ext.*}) a connector registered. A manifest on a name no connector registered used to
     * pass, return a clean 200, and sit in the list silent for ever.
     *
     * <p>An Entity's view is the exception that is served (#1833): a process on a {@code match:} Entity is evaluated on
     * the fused row whenever one of the Entity's sources changes. So the question moves to the sources — each must be a
     * table a row writer fills, or a change there would never reach the process.
     */
    private String cannotFire(long tenant, String onTable) {
        String entityName = EntityViewCompiler.entityNameFromView(onTable);
        if (entityName == null) {
            return tables.emitsRowEvents(tenant, onTable) ? null : cannotFireOn(onTable);
        }
        // The stored row, not this node's copy: another node may have re-applied the Entity (with joins:, or other sources)
        // since this registry loaded it, and this door decides what a process may be declared on.
        EntityManifest entity;
        try {
            entity = matchIndexes.storedEntity(tenant, onTable).orElse(null);
        } catch (UnreadableEntityException unreadable) {
            // written by another version: said as a refusal, without the parser's words (they quote the text it choked on);
            // a failure to reach the row is not caught here: it is the server's
            return "spec.on.table '" + onTable + "' is the view of an Entity whose stored definition cannot be read — apply the Entity again first";
        }
        if (entity == null || entity.sources() == null || entity.sources().isEmpty()) {
            return cannotFireOn(onTable) + " — no Entity is stored under that view";
        }
        if (!EntityProcessTargets.servable(entity)) {
            return "spec.on.table '" + onTable + "' is a resolution: Entity — a process on one is not supported yet;"
                + " declare it on a match: Entity, or on " + rawTables(entity);
        }
        for (EntityManifest.Source src : entity.sources()) {
            String table = src.fqn();
            if (!tables.emitsRowEvents(tenant, table)) {
                return "spec.on.table '" + onTable + "' fuses " + table + ", which cannot fire: data.row.changed is born only on"
                    + " the tables a connector's row writer fills, so a change there would never reach this process";
            }
        }
        for (EntityManifest.Join join : entity.joins()) {
            String table = EntityViewCompiler.SCHEMA + "." + join.table();
            if (!tables.emitsRowEvents(tenant, table)) {
                return "spec.on.table '" + onTable + "' joins " + table + ", which cannot fire: data.row.changed is born only on"
                    + " the tables a connector's row writer fills, so a change there would never re-evaluate the rows it reaches";
            }
        }
        return null;
    }

    private static String rawTables(EntityManifest entity) {
        return entity.sources().stream().filter(Objects::nonNull).map(EntityManifest.Source::fqn)
            .collect(Collectors.joining(" or "));
    }

    private static String cannotFireOn(String onTable) {
        return "spec.on.table '" + onTable + "' cannot fire: data.row.changed is born only on"
            + " the tables a connector's row writer fills (a connector.t_<name> table, or a hybrid table,"
            + " <schema>.<name>, usually ext.<name> (a REST endpoint's target or a one-shot ingest)), and this is"
            + " not one of them";
    }

    /** The stored manifest, as applied — lets the TUI's edit loop round-trip a process.
     *  Only the 200 carries yaml (set explicitly); every refusal is typed JSON by ApiErrors. */
    @GET
    @Path("/{name}/manifest")
    @Transactional
    public Response manifest(@PathParam("name") String name) {
        long tenant = RequireTenant.current();
        Response refusal = refuseUnlessHeld(name, store.findScope(tenant, name));
        if (refusal != null) return refusal;
        return store.findYaml(tenant, name)
                .map(yaml -> Response.ok(yaml).type("application/yaml").build())
                .orElseGet(() -> ApiErrors.notFound("unknown process: " + name));
    }

    public record EnabledRequest(Boolean enabled) {}

    /**
     * Removes one process for good. `enabled` existed as a column since the kind was born and
     * nothing could flip it, and no door could remove a manifest either: every experimental,
     * misdeclared or accepted-but-dead process was permanent without a DBA (#487).
     *
     * <p>Scope-bound like {@link #manifest}, and for the same reason: the 404 is answered from the
     * stored scope BEFORE anything is touched, so a bound admin cannot learn that a process they
     * may not hold exists by trying to delete it.
     */
    @DELETE
    @Path("/{name}")
    @Transactional
    public Response delete(@PathParam("name") String name) {
        long tenant = RequireTenant.current();
        Optional<String> scope = store.findScope(tenant, name);
        Response refusal = refuseUnlessHeld(name, scope);
        if (refusal != null) return refusal;
        // Recorded only when this call removed the row: two racing removals write one DELETE.
        if (store.delete(tenant, name)) {
            audit.record("Process", name, "DELETE", Map.of("scope", scope.get()));
        }
        return Response.noContent().build();
    }

    /**
     * Turns one process on or off. Disabling is the reversible half of {@link #delete}: the
     * manifest stays readable and re-appliable, and {@code RowEventGate} stops counting it as a
     * subscriber, so a table nothing else listens to also stops staging row events.
     */
    @PUT
    @Path("/{name}/enabled")
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional
    public Response setEnabled(@PathParam("name") String name, EnabledRequest body) {
        long tenant = RequireTenant.current();
        if (body == null || body.enabled() == null) {
            return ApiErrors.badRequest("body must carry {\"enabled\": true|false}");
        }
        Optional<String> scope = store.findScope(tenant, name);
        Response refusal = refuseUnlessHeld(name, scope);
        if (refusal != null) return refusal;
        if (body.enabled() && store.onMetric(tenant, name)) enableOnMetric(tenant, name);
        else store.setEnabled(tenant, name, body.enabled());
        // Turning a process off silences what it sends: who did it is recorded (#1234).
        audit.record("Process", name, "UPDATE", Map.of("scope", scope.get(), "enabled", body.enabled()));
        return Response.ok(new EnabledResult(name, body.enabled())).build();
    }

    public record EnabledResult(String name, boolean enabled) {}

    /** 404 when this tenant has no such process ({@code scope} empty), 403 when the caller's scopes
     *  exclude it, else null. The caller reads the scope, so a write can record it afterwards. */
    private Response refuseUnlessHeld(String name, Optional<String> scope) {
        if (scope.isEmpty()) {
            return ApiErrors.notFound("unknown process: " + name);
        }
        return ScopeGrants.allows(scope.get()) ? null : ApiErrors.scopeNotGranted();
    }

    @GET
    @Transactional
    public Response list() {
        long tenant = RequireTenant.current();
        List<Watching> processes = store.listWatching(tenant).stream()
                .filter(w -> ScopeGrants.allows(w.process().scope()))  // a bound user must not learn the rest exist
                .toList();
        // the watches are read only for a tenant that has a Process on a metric: one query, never one per Process
        Map<UUID, Watch> watches = processes.stream().noneMatch(w -> w.process().onMetric() != null) ? Map.of()
            : Jdbc.transaction(adminDs, "ProcessApplyResource.list", c -> {
                return ProcessWatchStore.states(c, tenant);
            });
        List<ProcessInfo> out = processes.stream()
                .map(w -> info(w.process(), w.process().onMetric() == null ? null : watches.get(w.id())))
                .toList();
        return Response.ok(out).build();
    }

    private static ProcessInfo info(StoredProcess p, Watch w) {
        if (w == null) return new ProcessInfo(p.name(), p.onTable(), p.onMetric(), p.emitType(), p.enabled(), null, null);
        return new ProcessInfo(p.name(), p.onTable(), p.onMetric(), p.emitType(), p.enabled(),
            w.state().name().toLowerCase(Locale.ROOT), w.reason());
    }
}

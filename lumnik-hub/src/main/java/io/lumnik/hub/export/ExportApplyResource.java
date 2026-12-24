package io.lumnik.hub.export;

import com.fasterxml.jackson.databind.JsonNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.ApplyDoorSupport;
import io.lumnik.hub.api.ApplyScopeBoundary;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.export.format.ColumnFormatterRegistry;
import io.lumnik.hub.export.run.ExportEntryDrainer;
import io.lumnik.hub.export.run.ExportObligations;
import io.lumnik.hub.manifest.HubYaml;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.process.ProcessManifestStore;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.unit.EntityUnits;
import io.lumnik.hub.unit.UnitsStore;
import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Curated writes to the export manifest store: apply = validate-then-upsert. Every field the
 * parser cannot check on its own — is the referenced entity real, is spec.scope one of its
 * declared scopes, is every spec.columns[i] one of its canonical columns — is asked here, after
 * the parser hands back a structurally valid manifest.
 */
@CallerBound
@Path("/api/exports/apply")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_integrator")
public class ExportApplyResource {

    static final Set<String> RESERVED_NAMES = Set.of("apply");

    @Inject ExportManifestStore store;
    @Inject EntityRegistry entities;
    @Inject AuditRecorder audit;
    @Inject ColumnFormatterRegistry formatters;
    @Inject WorkflowRegistry workflows;
    @Inject ExportEntryDrainer drainer;
    @Inject MetricStore metrics;
    @Inject ProcessManifestStore processes;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject UnitsStore units;

    private final ExportManifestParser parser = new ExportManifestParser();

    @POST
    @Consumes({"application/yaml", "text/yaml", MediaType.APPLICATION_JSON})
    public Response apply(String body) {
        long tenant = RequireTenant.current();
        // One explicit transaction, then the wake (#2234): the drainer no longer sees a queue this apply released only
        // once the transaction has committed — a wake from inside it could find the hold still there. A wake that
        // finds nothing to take costs one read.
        Response answer = QuarkusTransaction.requiringNew().call(() -> applied(tenant, body));
        if (answer.getStatus() == Response.Status.OK.getStatusCode()) drainer.wake();
        return answer;
    }

    private Response applied(long tenant, String body) {
        JsonNode root = ApiErrors.orBadRequest(() -> parser.readTree(HubYaml.unambiguous(body)));

        // Must run BEFORE unknownKeys(): these four names are never in the allowed-keys surface,
        // so the generic refusal below would otherwise reach spec.destination.password first and
        // this specific redirect would never fire.
        Optional<Response> credRefusal = parser.refuseInlineCredentials(root);
        if (credRefusal.isPresent()) return credRefusal.get();

        List<String> unknown = parser.unknownKeys(root);
        Optional<Response> unknownRefusal =
            ApplyDoorSupport.refuseUnknownKeys("Export", unknown, ExportManifestParser.honoredSurface());
        if (unknownRefusal.isPresent()) return unknownRefusal.get();

        ExportManifest manifest = ApiErrors.orBadRequest(() -> parser.parse(root));

        String name = manifest.name().strip().toLowerCase(Locale.ROOT);
        Optional<Response> slugRefusal = ApplyDoorSupport.refuseReservedOrInvalidSlug(name, RESERVED_NAMES);
        if (slugRefusal.isPresent()) return slugRefusal.get();

        if (!ScopeGrants.allows(manifest.scope())) {
            return ApiErrors.scopeNotGranted();
        }

        // ORDERED — read, then write, which a race can jump; the store re-asks atomically below.
        // It runs HERE, before the entity is even resolved, for ViewApplyResource's own reason:
        // the cross-checks below name the entity's declared scopes and its canonical columns, and
        // entity names are hub-wide — so a caller refused for the NAME must not
        // read another scope's entity shape on the way out (#582). It also refuses before the
        // audit record below and any future side effect this one cannot roll back (#509).
        ApplyScopeBoundary.refuseUnlessCallerHoldsScope(store.findScope(tenant, name));
        if (manifest.metric() != null) return appliedMetric(tenant, name, manifest, body);
        if (manifest.decisions() != null) return appliedDecisions(tenant, name, manifest, body);

        EntityManifest entity = entities.findReloadingIfMissing(tenant, manifest.entity());
        if (ExportDefinitionCheck.resolve(manifest, entity, ExportDefinitionCheck.kinds(adminDs, manifest, entity),
                formatters, () -> Jdbc.transaction(adminDs, "ExportApplyResource.units", c -> {
                    return new ExportDefinitionCheck.Vocabularies(EntityUnits.vocabulary(c, entity),
                        UnitsStore.vocabulary(c, ManifestOwner.of(tenant)));
                }))
                instanceof ExportDefinitionCheck.Problem problem) {
            return ApiErrors.badRequest(problem.sentence());
        }

        // spec.on (#2233): the Workflow's scope is asked before anything else about it is said. A bound caller outside it
        // learns that it exists, as every Workflow door tells, but never its scope nor the entries it declares.
        if (manifest.on() != null) {
            Optional<WorkflowGraph> workflow = ExportSubscription.workflow(workflows, tenant, manifest.on().workflow());
            if (workflow.isPresent() && !ScopeGrants.allows(workflow.get().scope())) return ApiErrors.scopeNotGranted();
            Optional<String> unfit = ExportSubscription.problem(manifest.on(), manifest.scope(), workflow, entity);
            if (unfit.isPresent()) return ApiErrors.badRequest("spec.on: " + unfit.get());
        }

        // entity.name(), not manifest.entity(): EntityRegistry resolves case-insensitively, so
        // storing the raw spelling would let `AcmeCustomer` and `acmecustomer` sit in two rows
        // naming one entity — a later ticket querying entity_name would see two.
        // #2485: checked against the Entity as stored, held shared: an Entity's apply moving a unit meanwhile waits for
        // this one, or this one sees it — never a unit it was not checked against acknowledged unseen
        if (!store.entityAsRead(tenant, entity))
            return ApiErrors.conflict("Entity " + entity.name() + " was applied while this export was: apply the export "
                + "again");
        // #2516: and the metrics it joins: one moving the unit of a joined column waits for this apply, or committed
        // before, and the suspension it wrote is lifted below, said
        store.holdJoinedMetrics(entity);
        // a unit moved under it: this apply, rewriting the row, acknowledges the units it now delivers
        Optional<String> unitSuspended = store.unitSuspended(tenant, name);
        ApplyScopeBoundary.refuseUnlessApplied(store.upsert(tenant, name, manifest.scope(),
            entity.name(), null, null, manifest.destination().kind(), manifest.schedule(), manifest.on(), null, body,
            ScopeGrants.granted().orElse(null)));

        // entity.name(), not manifest.entity(), here too — same reason as the store call above:
        // the caller's raw spelling and the canonical one can differ, and reporting the raw one
        // here would make `apply`'s own response disagree with what `list`/`get` show for the
        // same row.
        audit.record("Export", name, "APPLY", Map.of(
            "scope", manifest.scope(),
            "entity", entity.name(),
            "manifest_sha256", AuditRecorder.sha256(body)));

        // The deliveries still waiting take this definition when their turn comes: the upsert's row lock, held until this
        // transaction commits, is what a drainer's claim waits on, so none is counted here and taken under the old one.
        Map<String, Object> answer = new LinkedHashMap<>(Map.of(
            "name", name, "scope", manifest.scope(), "entity", entity.name()));
        // Those reserved under another entry, entity or scope fail when their turn comes: never promised, counted apart.
        ExportObligations.Waiting waiting = store.waiting(tenant, name, manifest.on(), entity.name(), manifest.scope());
        if (manifest.on() != null) answer.put("waiting", waiting.taking());
        if (waiting.failing() > 0) answer.put("failing", waiting.failing());
        // Every apply releases a held queue, an identical one too: the apply is the gesture (#2234, spec §10).
        store.release(tenant, name).ifPresent(r -> answer.put("resumed", r.state()));
        unitSuspended.ifPresent(cause -> answer.put("unitSuspension", cause));   // lifted: what it was
        return Response.ok(answer).build();
    }

    /**
     * An Export of a materialised metric's newest result (#2242): the metric as it is now, its scope, its view's columns.
     * Sent by hand, or on its publication (#2243): no cron to store. Its name, as source and subscription, is the
     * metric's own spelling.
     */
    private Response appliedMetric(long tenant, String name, ExportManifest manifest, String body) {
        Optional<MetricStore.StoredMetric> metric = metrics.find(tenant, manifest.metric());
        if (MetricSource.resolve(manifest, metric, metric.isEmpty() ? Set.of()
                    : MetricSource.viewColumns(adminDs, metric.get().name()), formatters,
                () -> units.vocabulary(ManifestOwner.of(tenant)))
                instanceof ExportDefinitionCheck.Problem problem)
            return ApiErrors.badRequest(problem.sentence());
        String metricName = metric.orElseThrow().name();
        ApplyScopeBoundary.refuseUnlessApplied(store.upsert(tenant, name, manifest.scope(), null, metricName, null,
            manifest.destination().kind(), null, null, manifest.onMetric() == null ? null : metricName, body,
            ScopeGrants.granted().orElse(null)));
        audit.record("Export", name, "APPLY", Map.of(
            "scope", manifest.scope(),
            "metric", metricName,
            "manifest_sha256", AuditRecorder.sha256(body)));
        Map<String, Object> answer = new LinkedHashMap<>(Map.of("name", name, "scope", manifest.scope(),
            "metric", metricName));
        store.release(tenant, name).ifPresent(r -> answer.put("resumed", r.state()));
        return Response.ok(answer).build();
    }

    /**
     * An Export of the open decisions of the listed Processes in its scope (#2294): each Process exists in the tenant
     * and is of the Export's scope, asked in declared order. A run never reads them again: a decision keeps the scope
     * it was born in. Sent by hand or on its cron.
     */
    private Response appliedDecisions(long tenant, String name, ExportManifest manifest, String body) {
        for (String process : manifest.decisions()) {
            Optional<String> scope = processes.findScope(tenant, process);
            if (scope.isEmpty())
                return ApiErrors.badRequest("spec.source.decisions.processes: no process named '" + process + "'");
            if (!scope.get().equals(manifest.scope()))
                return ApiErrors.badRequest("spec.scope '" + manifest.scope() + "' is not the scope of process '"
                    + process + "'");
        }
        ApplyScopeBoundary.refuseUnlessApplied(store.upsert(tenant, name, manifest.scope(), null, null,
            manifest.decisions(), manifest.destination().kind(), manifest.schedule(), null, null, body,
            ScopeGrants.granted().orElse(null)));
        audit.record("Export", name, "APPLY", Map.of(
            "scope", manifest.scope(),
            "processes", manifest.decisions(),
            "manifest_sha256", AuditRecorder.sha256(body)));
        Map<String, Object> answer = new LinkedHashMap<>(Map.of("name", name, "scope", manifest.scope(),
            "processes", manifest.decisions()));
        // a delivery an earlier entry or metric definition left waiting fails at its turn: counted, as the entity path does
        ExportObligations.Waiting waiting = store.waiting(tenant, name, null, null, manifest.scope());
        if (waiting.failing() > 0) answer.put("failing", waiting.failing());
        store.release(tenant, name).ifPresent(r -> answer.put("resumed", r.state()));
        return Response.ok(answer).build();
    }
}

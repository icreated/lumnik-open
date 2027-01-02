package io.lumnik.hub.workflow;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.extraction.spi.ExtractionSink;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.ApplyDoorSupport;
import io.lumnik.hub.api.ApplyScopeBoundary;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.entity.EntityDefinitionLock;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.MetricJoiners;
import io.lumnik.hub.entity.TableScope;
import io.lumnik.hub.entity.UnreadableEntityException;
import io.lumnik.hub.manifest.HubYaml;
import io.lumnik.hub.manifest.ModuleManifestRegistry;
import io.lumnik.hub.process.RowColumnFit;
import io.lumnik.hub.rag.chunk.WorkflowChunkBuilder;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.workflow.entry.EntryEpochs;
import io.lumnik.hub.workflow.entry.EntryStore;
import io.lumnik.hub.workflow.entry.EntryWriters;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.inject.Instance;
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

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Applies a kind:Workflow manifest: structural parse, unknown-key refusal, upsert, then the
 * data-truth report — undeclared values and unobserved states surfaced, never blocking.
 * Chunks are (re)indexed here, at apply time, per tenant with the manifest's scope as tag:
 * the startup PlatformIndexer indexes as tenant 0 "system" and cannot carry tenant manifests.
 * Sink absence (open edition) is silent — the declaration stands on its own.
 */
@CallerBound
@Path("/api/workflows")
@Produces(MediaType.APPLICATION_JSON)
@RequiresPermission("lm_integrator")
public class WorkflowApplyResource {

    private static final Logger LOG = Logger.getLogger(WorkflowApplyResource.class);

    @Inject WorkflowManifestStore store;
    @Inject AuditRecorder audit;
    @Inject WorkflowDataTruth truth;
    @Inject WorkflowChunkBuilder chunkBuilder;
    @Inject SchemaCardStore cards;
    @Inject ModuleManifestRegistry modules;
    @Inject Instance<ExtractionSink> sinks;
    @Inject WorkflowChunks chunks;
    @Inject EntryWriters entryWriters;
    @Inject EntryEpochs entryEpochs;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    static final String NOT_INDEXED_AI_OFF = "not indexed for chat: the AI is switched off "
        + "(LUMNIK_AI_ENABLED=false); apply it again once it is on";

    private final WorkflowManifestParser parser = new WorkflowManifestParser();

    /** {@code warnings}: what the apply did not do though it answers 200; absent when empty. */
    public record ApplyResult(String name, String scope, String table, String column,
                              WorkflowDataTruth.Report dataTruth,
                              @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> warnings,
                              @JsonInclude(JsonInclude.Include.NON_EMPTY) List<EntryInfo> entries) {}
    /** {@code reason}: why the hub disabled it (#2316); absent when it did not. */
    public record WorkflowInfo(String name, String table, String column, String scope, boolean enabled,
                               @JsonInclude(JsonInclude.Include.NON_EMPTY) List<EntryInfo> entries,
                               @JsonInclude(JsonInclude.Include.NON_NULL) String reason) {}

    /**
     * One {@code spec.entries} entry and where its epoch stands (#2232): {@code UNKNOWN} until its baseline is taken,
     * {@code OBSERVING}, or {@code SUSPENDED} with the reason. The list leaves {@code states} out: the manifest has them.
     */
    public record EntryInfo(String name, @JsonInclude(JsonInclude.Include.NON_NULL) List<String> states, String state,
                            @JsonInclude(JsonInclude.Include.NON_NULL) String reason) {}

    // Deliberately NOT @Transactional: index() must run with no ambient transaction (its javadoc
    // says why). Only truth.check needs a transaction, and it gets its own below. The stores here
    // use the admin datasource, which is configured transactions=disabled, so they never needed
    // the ambient one.
    @POST
    @Path("/apply")
    @Consumes({"application/yaml", "text/yaml", MediaType.APPLICATION_JSON})
    public Response apply(String body) {
        long tenant = RequireTenant.current();

        JsonNode root = ApiErrors.orBadRequest(() -> parser.readTree(HubYaml.unambiguous(body)));
        WorkflowManifest m = ApiErrors.orBadRequest(() -> parser.parseStrictly(root));
        List<String> unknown = parser.unknownKeys(root);
        Optional<Response> unknownRefusal =
            ApplyDoorSupport.refuseUnknownKeys("Workflow", unknown, WorkflowManifestParser.honoredSurface());
        if (unknownRefusal.isPresent()) return unknownRefusal.get();

        // May this user declare into that scope at all? BEFORE the card lookup, because a 404
        // "no schema for scope 'x'" would otherwise tell a bound integrator which scopes exist —
        // the refusal must read the same for a real scope and an invented one. Same order, same
        // words as ViewApplyResource: one boundary, not one per kind.
        if (!ScopeGrants.allows(m.scope())) {
            return ApiErrors.scopeNotGranted();
        }

        // …and the NAME is the other half of the address. store.upsert conflicts on
        // (tenant_id, name) and sets scope = EXCLUDED.scope, so declaring into a scope you hold
        // under a name that belongs to one you do not would re-home that lifecycle — manifest,
        // chunk and observation ledger — into a scope its owner does not hold. Same words as the
        // check above, so the two refusals are indistinguishable (#509).
        //
        // ORDERED — read, then write — which a race can jump; the store re-asks atomically and
        // refuseUnlessApplied below is that second answer. This earlier one is kept because it
        // refuses BEFORE the 404 further down names a scope and before the refusal below names
        // another scope's owner, and a caller refused for the NAME must not read either (#582).
        ApplyScopeBoundary.refuseUnlessCallerHoldsScope(store.findScope(tenant, m.name()));

        // The scope must be a real, discovered scope. A typo'd `scope: demoo` used to be
        // accepted in silence: 200, clean report — and a chunk tagged with a scope nobody
        // holds, so every scope-bound user never retrieves it and the chat resumes inventing
        // lifecycles. Only the SCOPE is checked: the trigger table is deliberately NOT
        // required to be in the card, because declaring a lifecycle before ingesting the data
        // is a valid order of operations (that is why `tableMissing` is a legitimate outcome).
        // 404 and this exact message, verbatim from ProcessApplyResource: two sibling apply
        // doors answering the identical condition ("this scope has no schema card yet") with
        // different status codes is the drift that makes an integrator — and lm — special-case
        // one kind for no reason. kind:Workflow is kind:Process's sibling in the same house.
        Optional<SchemaCard> card = cards.load(tenant, m.scope());
        if (card.isEmpty()) {
            return ApiErrors.notFound("no schema for scope '" + m.scope() + "' — run discovery first");
        }

        // …and the table must not belong to a scope this caller does not hold. The scope check
        // above answers "may you declare INTO this scope"; it says nothing about which table you
        // then point at, so a scope-bound integrator could name another scope's ingest table and
        // read up to LIMIT distinct values of any column of it out of the data-truth report below.
        // The sibling door already refuses this — ViewResolver.findTable resolves the table against
        // the scope's card — and a workflow had no equivalent.
        //
        // Three cases, and only the third is refused, which is what keeps declaring-before-ingesting
        // legal: the table is in MY card (fine), in NO card (fine — it may simply not be ingested
        // yet, the `tableMissing` case), or in someone else's alone (refused). A table may appear in
        // several cards, so "mine" is checked first rather than inferred from the other query.
        if (!card.get().tableNames().contains(m.table())
                && cards.findOtherScopeAdvertising(tenant, m.scope(), m.table()).isPresent()) {
            return ApiErrors.badRequest(
                "spec.on.table " + m.table() + " belongs to another scope — a workflow may "
                    + "only watch a table of its own scope. Declare it in the scope that owns the "
                    + "table, or point at a table of '" + m.scope() + "'");
        }

        // A column has exactly one lifecycle. Without this, renaming a workflow and re-applying
        // leaves the old manifest AND its chunk alive: two declared graphs over the same column,
        // both retrieved, and the chat must choose — the confident-wrong failure this feature
        // exists to prevent.
        Optional<WorkflowManifestStore.ColumnOwner> owner =
            store.findOtherOnColumn(tenant, m.table(), m.column(), m.name());
        if (owner.isPresent()) {
            return ApiErrors.badRequest(columnTaken(m, owner.get()));
        }

        // store.upsert / truth.check throw a bare RuntimeException on anything beyond the
        // modeled "table missing" case (e.g. a DB outage) — caught here so the caller gets a
        // stable JSON error that quotes nothing of the failure (a driver message can name a
        // table, a role or a value); the real exception is logged server-side (#1316).
        try {
            // granted().orElse(null) — empty Optional means unscoped, i.e. every scope. The
            // write's own answer goes straight into the void guard, so it cannot be had and
            // dropped. It THROWS, like its siblings, and reaches the wire intact because the
            // WebApplicationException arm below re-throws ahead of the broad catch.
            // A zone says where a date-only or a wall-clock column is read; a timestamp with a zone
            // carries its own instant, so a declared zone over one is an option that does nothing
            // (#1448). Refused before storing, and only when the column is there to say so: a column
            // not yet ingested is the report's business. Inside the try: a failed read is the
            // stable error below, like the store's.
            if (m.due() != null && m.due().zone() != null && truth.dueColumnIsAnInstant(m)) {
                return ApiErrors.badRequest("spec.due.zone has no effect on " + m.table() + "." + m.due().column()
                    + ": a timestamp with time zone carries its own instant — drop spec.due.zone");
            }
            // An order the relation cannot give is refused before storing, and only when the relation is there
            // to say so (#1588): a relation not yet ingested is the report's business, as for the due column.
            String orderProblem = truth.orderProblem(m);
            if (orderProblem != null) return ApiErrors.badRequest(orderProblem);
            // …and so is a cited or declared column it lacks, named the way a Process door names it.
            String contextProblem = truth.contextProblem(m);
            if (contextProblem != null) return ApiErrors.badRequest(contextProblem);
            // An entry promises every OUTSIDE → INSIDE: a writer that cannot see a document come back refuses it (#2232).
            if (!m.entries().isEmpty()) {
                Optional<String> blind = entryWriters.blindness(tenant, m.table());
                if (blind.isPresent()) return ApiErrors.badRequest(blind.get());
            }
            WorkflowGraph g = WorkflowGraph.from(m);
            // The manifest and its entries' epochs in one transaction (#2232): a consumer never reads the new manifest
            // beside an old watch, and a hub that stops between the two leaves neither.
            Applied applied = Jdbc.transaction(adminDs, "WorkflowApplyResource.apply", c -> {
                // #2288, #2300: a lifecycle over a metric's value would move with a generation no document of it can
                // name. #2316: judged under the Entity's definition lock, so an Entity apply in flight is read as it
                // commits, and one after waits for this commit and judges this Workflow
                try {
                    unwatchable(c, tenant, m).ifPresent(why -> {
                        throw new WebApplicationException(ApiErrors.badRequest(why.sentence()
                            + (why.gone() ? " — name a column the entity's rows hold" : "")));
                    });
                } catch (UnreadableEntityException unreadable) {
                    // the parser's words quote the text it choked on: structure only, as the Process door says it
                    throw new WebApplicationException(ApiErrors.badRequest("spec.on.table '" + m.table() + "' is the view "
                        + "of an Entity whose stored definition cannot be read — its owner applies it again first, the "
                        + "hub's administrator for a shared Entity"));
                }
                WorkflowManifestStore.Upserted upserted =
                    store.upsert(c, tenant, m, body, ScopeGrants.granted().orElse(null));
                ApplyScopeBoundary.refuseUnlessApplied(upserted.outcome());
                List<String> said = new ArrayList<>(entryEpochs.reconcile(c, tenant, g));
                upserted.cleared().ifPresent(said::add);
                if (!WorkflowManifestStore.held(c, tenant, m.name()).orElseThrow().enabled())
                    said.addFirst(ApplyDoorSupport.stillDisabled("workflow", m.name()));
                if (!TableScope.carried(c, tenant, g.scope(), g.table())) said.add(TableScope.left(g.scope(), g.table()));
                return new Applied(said, upserted.guard());
            });
            List<String> warnings = applied.warnings();
            // truth.check issues SET LOCAL, which needs an ambient transaction (see
            // TenantRlsScope); index() must NOT have one. Scoping the transaction to the check
            // alone is what separates them — see the javadoc on index().
            WorkflowDataTruth.Report report =
                QuarkusTransaction.requiringNew().call(() -> truth.check(tenant, g));
            // What this answer reports is what the next ingestion check already knows (#1589). A probe
            // that could not run reported nothing, so it leaves the memory as it was.
            if (!report.checkUnavailable()) {
                store.rememberReported(tenant, m.name(), applied.guard(),
                    report.undeclared().stream().map(WorkflowDataTruth.ValueCount::value).toList());
            }
            index(tenant, g);
            // Switched off, the lifecycle is stored but nothing reaches the chat's corpus: say it, or the
            // integrator never learns the apply must be repeated once the AI is back (#1896). Not when
            // the RAG module is absent (Open): turning a setting on would never index it.
            // An undeclared value is neither inside nor outside: a document holding one enters only once seen outside
            // (§15.2). The report just named those values; say what they mean for each entry.
            if (!report.checkUnavailable() && !report.undeclared().isEmpty()) {
                m.entries().forEach(e -> warnings.add("entry " + e.name() + ": a document holding a value no state "
                    + "declares enters only after it has been seen outside — declare it as an alias first"));
            }
            if (modules.ragSwitchedOff()) warnings.add(NOT_INDEXED_AI_OFF);
            // Audit P4: same rationale as ViewApplyResource — the store writes raw JDBC,
            // nothing else records the apply.
            audit.record("WorkflowManifest", m.name(), "APPLY", Map.of(
                "scope", m.scope(), "table", m.table(), "column", m.column(),
                "manifest_sha256", AuditRecorder.sha256(body)));
            return Response.ok(
                new ApplyResult(m.name(), m.scope(), m.table(), m.column(), report, warnings,
                    entriesOf(tenant, m))).build();
        } catch (WebApplicationException e) {
            // A refusal this door already dressed is not a store failure. WebApplicationException
            // IS a RuntimeException, so without this arm the broad catch below would swallow every
            // 403/404/400 raised inside the try and re-serve it as an anonymous 500 — the scope
            // refusal above first, and whatever a future edit adds here after it (#582).
            throw e;
        } catch (RuntimeException e) {
            // The pre-check above (findOtherOnColumn) is not a lock: two concurrent applies of
            // different names on the same column can both pass it under READ COMMITTED, and the
            // loser hits V32's uq_workflow_manifest_tenant_column constraint inside store.upsert
            // — a unique-violation (SQLSTATE 23505), wrapped once as a bare RuntimeException by
            // the store. That is the exact condition the pre-check refuses with 400, just caught
            // a beat later — so it gets the same 400 surface, not a leaked 500. Unwrapped by
            // SQLSTATE, not by message text, because the store's wrapping is free to change its
            // wording without this becoming a silent regression to 500.
            if (isUniqueViolation(e)) {
                return ApiErrors.badRequest(
                    "column " + m.table() + "." + m.column() + " already has a declared lifecycle"
                        + " — a column has exactly one lifecycle; re-apply under its existing name"
                        + " to update it");
            }
            LOG.errorf(e, "workflow apply failed for tenant %d, workflow %s", tenant, m.name());
            return ApiErrors.status(500, "workflow apply failed").build();
        }
    }

    /** What the apply's transaction leaves: what it has to say, and the guard of the memory the Workflow now holds. */
    private record Applied(List<String> warnings, UUID guard) {}

    /** Why a lifecycle cannot watch its Entity's rows, in structure; {@code gone}: a column its view does not return. */
    private record Unwatchable(String sentence, boolean gone) {}

    /**
     * The first column the lifecycle reads (its status, key, order, due date) that its Entity's view does not return
     * (#2412), else the first it joins from a metric or computes as a formula (#2300), read under the Entity's definition
     * lock, shared, as an Entity's apply holds it exclusive while it judges the Workflows on its view (#2316). A stored
     * definition that cannot be read throws {@link UnreadableEntityException}: each door fails closed, as #2304's Process
     * doors do.
     */
    private static Optional<Unwatchable> unwatchable(Connection c, long tenant, WorkflowManifest m) {
        String entity = EntityViewCompiler.entityNameFromView(m.table());
        if (entity == null) return Optional.empty();
        EntityDefinitionLock.shared(c, entity);
        // a bound caller that does not read the Entity is not told which metric it joins
        return MetricJoiners.readableEntity(c, tenant, entity).flatMap(e -> WorkflowColumnFit.gone(m, e.viewColumnSet())
            .map(gone -> new Unwatchable(gone.sentence(m.table()), true))
            .or(() -> WorkflowColumnFit.of(m, e).map(misfit -> new Unwatchable(
                misfit.sentence(m.table(), e.name(), ScopeGrants.allowsAll(e.scopes())), false))));
    }

    /**
     * #2316: a Workflow is enabled only on columns its Entity's rows hold, as stored now: a 409 with the apply door's
     * sentence, applying it again fits it; a column its view no longer returns (#2412), also the Entity applied with it
     * again. A disabled Workflow is not judged by an Entity's apply: its enable is. No Entity under its view refuses too
     * (#2746), though its apply asks for none: a lifecycle may be declared first. Of a stored manifest that no longer parses
     * ({@code m} empty) that alone is judged, by the table stored beside it; a stored Entity that cannot be read refuses.
     * {@code row} is held, and its Entity's definition shared, by the caller.
     */
    private static void requireEnableable(Connection c, long tenant, String name, WorkflowManifestStore.Row row,
                                          Optional<WorkflowManifest> m) {
        String entity = EntityViewCompiler.entityNameFromView(row.table());
        if (entity == null) return;
        Optional<Unwatchable> why;
        try {
            // one enabled already, declared before its Entity, is left as it is
            if (MetricJoiners.readableEntity(c, tenant, entity).isEmpty() && !row.enabled())
                RowColumnFit.noEntity(c, tenant, entity, row.table()).ifPresent(absent -> {
                    throw new WebApplicationException(ApiErrors.conflict("workflow " + name + " cannot be enabled: " + absent));
                });
            why = m.flatMap(manifest -> unwatchable(c, tenant, manifest));
        } catch (UnreadableEntityException unreadable) {
            throw new WebApplicationException(ApiErrors.conflict("workflow " + name + " cannot be enabled: the stored "
                + "definition of its Entity cannot be read — its owner applies it again first, the hub's administrator "
                + "for a shared Entity"));
        }
        why.ifPresent(unwatchable -> {
            throw new WebApplicationException(ApiErrors.conflict("workflow " + name + (unwatchable.gone()
                ? " cannot be enabled: " + unwatchable.sentence() + WorkflowColumnFit.GONE_GESTURE
                : " cannot be enabled until it is applied again: " + unwatchable.sentence())));
        });
    }

    /**
     * The refusal for a column that already carries a lifecycle — and how much of the owner it
     * may say.
     *
     * <p>The NAME is what makes this actionable ("re-apply under that name to update it"), and it
     * is also a name out of another scope's card when the caller does not hold the owner's scope.
     * {@code WorkflowManifestStore.findOtherOnColumn} says why the lookup itself cannot be
     * scope-filtered; the consequence is that the boundary is drawn here, in the wording (#516).
     * Reaching it at all takes a table advertised in BOTH cards: the check just above refuses a
     * table that belongs only to another scope.
     *
     * <p>The foreign branch still says the column is taken and by a scope the caller does not
     * hold, because a refusal that named nothing would send an integrator to guess the name and
     * meet a 403 there instead. Naming "another scope" is the same disclosure the table
     * check above already makes at this very door.
     */
    private static String columnTaken(WorkflowManifest m, WorkflowManifestStore.ColumnOwner owner) {
        String head = "column " + m.table() + "." + m.column() + " already has a declared lifecycle";
        if (!ScopeGrants.allows(owner.scope())) {
            return head + ", in a scope you do not hold — a column has exactly one lifecycle; "
                + "ask the integrator who owns that scope, or watch another column";
        }
        return head + ": workflow '" + owner.name() + "' — a column has exactly one lifecycle; "
            + "re-apply under the name '" + owner.name() + "' to update it";
    }

    private static final String UNIQUE_VIOLATION_SQLSTATE = "23505";

    /** The stored manifest; empty when it no longer parses (the registry says so when it skips one). */
    private Optional<WorkflowManifest> manifestOf(String yaml) {
        try {
            return Optional.of(parser.parse(yaml));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** Its graph; empty when it cannot be drawn. */
    private static Optional<WorkflowGraph> graphOf(WorkflowManifest m) {
        try {
            return Optional.of(WorkflowGraph.from(m));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** The manifest's entries, each with where its epoch stands now. */
    private List<EntryInfo> entriesOf(long tenant, WorkflowManifest m) {
        Map<String, EntryStore.EntryState> states = store.entryStates(tenant).stream()
            .filter(e -> e.workflow().equals(m.name()))
            .collect(Collectors.toMap(EntryStore.EntryState::entry, e -> e));
        return m.entries().stream().map(e -> {
            EntryStore.EntryState at = states.get(e.name());
            return new EntryInfo(e.name(), e.states(), at == null ? null : at.state(), at == null ? null : at.reason());
        }).toList();
    }

    private static boolean isUniqueViolation(Throwable e) {
        return UNIQUE_VIOLATION_SQLSTATE.equals(Jdbc.sqlStateOf(e));
    }

    @GET
    @Transactional
    public Response list() {
        long tenant = RequireTenant.current();
        Map<String, List<EntryInfo>> entries = store.entryStates(tenant).stream().collect(
            Collectors.groupingBy(EntryStore.EntryState::workflow, Collectors.mapping(
                e -> new EntryInfo(e.entry(), null, e.state(), e.reason()), Collectors.toList())));
        List<WorkflowInfo> out = store.listByTenant(tenant).stream()
            .filter(w -> ScopeGrants.allows(w.scope()))   // a bound user must not learn the rest exist
            .map(w -> new WorkflowInfo(w.name(), w.table(), w.column(), w.scope(), w.enabled(),
                entries.getOrDefault(w.name(), List.of()), w.disabledReason()))
            .toList();
        return Response.ok(out).build();
    }

    /** The stored manifest, as applied — the TUI/CLI edit round-trip. Mirror of kind:Process. */
    @GET
    @Path("/{name}/manifest")
    @Transactional
    public Response manifest(@PathParam("name") String name) {
        long tenant = RequireTenant.current();
        Response refusal = refuseUnlessHeld(name, store.findScope(tenant, name));
        if (refusal != null) return refusal;
        return store.findYaml(tenant, name)
            .map(yaml -> Response.ok(yaml).type("application/yaml").build())
            .orElseGet(() -> ApiErrors.notFound("unknown workflow: " + name));
    }

    public record EnabledRequest(Boolean enabled) {}
    public record EnabledResult(String name, boolean enabled) {}

    /**
     * Removes one workflow for good — the delete gesture #487 gave kind:Process, missing here
     * (#507). Scope-bound like {@link #manifest}: the 404 is answered from the stored scope
     * BEFORE anything is touched, so a bound integrator cannot learn that a lifecycle they may
     * not hold exists by trying to delete it.
     *
     * <p>Deliberately NOT {@code @Transactional} — same reason as {@link #apply}: {@link
     * WorkflowChunks#clear} calls the sink and must run with no ambient JTA transaction (review round
     * on #507; a deleted workflow's chunk was otherwise left servable, so the chat could keep
     * answering from a lifecycle that no longer exists).
     */
    @DELETE
    @Path("/{name}")
    public Response delete(@PathParam("name") String name) {
        long tenant = RequireTenant.current();
        Optional<String> scope = store.findScope(tenant, name);
        Response refusal = refuseUnlessHeld(name, scope);
        if (refusal != null) return refusal;
        boolean removed = store.delete(tenant, name);
        chunks.clear(tenant, name);
        // Same rationale as the apply's record: the store writes raw JDBC (#1232). Only the
        // removal that removed it is recorded (#1237).
        if (removed) {
            audit.record("WorkflowManifest", name, "DELETE", Map.of("scope", scope.get()));
        }
        return Response.noContent().build();
    }

    /**
     * Turns one lifecycle on or off. Disabling is the reversible half of {@link #delete}: the
     * manifest stays readable and re-appliable, and {@code WorkflowRegistry}/
     * {@code WorkflowDormancySweep} already filter on {@code enabled} — this door is the hand
     * that was missing to reach the switch (#507).
     *
     * <p>Also the reversible half of {@link WorkflowChunks#clear}: disabling clears the chunk the same
     * way delete does (review round on #507 — the promise that the hub stops treating this as
     * a live lifecycle must hold for what the chat can retrieve too), and enabling rebuilds it
     * from the stored manifest rather than leaving the corpus silently missing it until a future
     * re-apply. Deliberately NOT {@code @Transactional}, same reason as {@link #delete}.
     */
    @PUT
    @Path("/{name}/enabled")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response setEnabled(@PathParam("name") String name, EnabledRequest body) {
        long tenant = RequireTenant.current();
        if (body == null || body.enabled() == null) {
            return ApiErrors.badRequest("body must carry {\"enabled\": true|false}");
        }
        Optional<String> scope = store.findScope(tenant, name);
        Response refusal = refuseUnlessHeld(name, scope);
        if (refusal != null) return refusal;
        Optional<Switched> done;
        do {
            done = Jdbc.transaction(adminDs, "WorkflowApplyResource.setEnabled", c -> {
                return switchOver(c, tenant, name, body.enabled());
            });
        } while (done.isEmpty());
        Switched now = done.get();
        // Turning a lifecycle off silences its dormancy alerts: who did it is recorded (#1232).
        audit.record("WorkflowManifest", name, "UPDATE",
            Map.of("scope", now.scope(), "enabled", body.enabled()));
        if (body.enabled()) {
            now.graph().ifPresent(graph -> index(tenant, graph));
        } else {
            chunks.clear(tenant, name);
        }
        return Response.ok(new EnabledResult(name, body.enabled())).build();
    }

    /** The Workflow as it was switched: its scope, and its graph when it was enabled and its stored manifest still parses. */
    private record Switched(String scope, Optional<WorkflowGraph> graph) {}

    /**
     * The switch, on the row as it is once held: an apply may have moved the Workflow to another table or scope since the
     * door read it, a removal taken it. Empty when it moved to another Entity's view (#2746): that Entity's lock comes
     * before the row's, as in an Entity's own apply and delete, so the caller ends this transaction and asks again.
     */
    private Optional<Switched> switchOver(Connection c, long tenant, String name, boolean enable) {
        String entity = enable ? WorkflowManifestStore.tableOf(c, tenant, name).map(EntityViewCompiler::entityNameFromView)
            .orElse(null) : null;
        if (entity != null) EntityDefinitionLock.shared(c, entity);
        WorkflowManifestStore.Row row = WorkflowManifestStore.held(c, tenant, name)
            .orElseThrow(() -> new WebApplicationException(refuseUnlessHeld(name, Optional.empty())));
        Response refusal = refuseUnlessHeld(name, Optional.of(row.scope()));
        if (refusal != null) throw new WebApplicationException(refusal);
        // a stored manifest that no longer parses can still be switched: only its entries and its index need the graph
        Optional<WorkflowManifest> stored = enable ? manifestOf(row.yaml()) : Optional.empty();
        Optional<WorkflowGraph> graph = stored.flatMap(WorkflowApplyResource::graphOf);
        if (enable) {
            if (!Objects.equals(entity, EntityViewCompiler.entityNameFromView(row.table()))) return Optional.empty();
            // #2316: an Entity applied while it was off may have made a column it watches a figure computed elsewhere
            requireEnableable(c, tenant, name, row, stored);
        }
        store.setEnabled(c, tenant, name, enable);
        // Disabling closes its entries with the switch (#2232): an evaluation holding the graph publishes nothing
        // after this commit. Enabling a disabled Workflow starts each entry's epoch again: what happened while it
        // was off was not observed. Enabling an enabled one changes nothing.
        if (!enable) EntryStore.suspendWorkflow(c, tenant, name, "the workflow is disabled");
        else if (!row.enabled()) graph.ifPresent(g -> entryEpochs.restart(c, tenant, g, "the workflow was enabled"));
        return Optional.of(new Switched(row.scope(), graph));
    }

    /** 404 when this tenant has no such workflow ({@code scope} empty), 403 when the caller's scopes
     *  exclude it, else null. The caller reads the scope, so a write can record it afterwards. */
    private Response refuseUnlessHeld(String name, Optional<String> scope) {
        if (scope.isEmpty()) {
            return ApiErrors.notFound("unknown workflow: " + name);
        }
        return ScopeGrants.allows(scope.get()) ? null : ApiErrors.scopeNotGranted();
    }

    /**
     * Replace this workflow's chunks for this tenant; sink.index is idempotent per (tenant, source).
     *
     * <p><b>Must be called with NO ambient JTA transaction.</b> The RAG sink runs its own
     * transaction on a connection from the default datasource, and while a JTA transaction is
     * active Agroal enlists that connection as soon as it hands it out. Enlisted, the sink refuses
     * it before writing anything (#1649). When the transaction already holds another datasource
     * (truth.check's readonly), the enlistment itself fails, the caller's transaction is marked
     * rollback-only, and Narayana logs {@code XAER_RMERR} rolling it back.
     * {@code PlatformIndexer.reindex()} is not transactional, so startup indexing always worked and
     * this was invisible until a live run of the WOW act hit it — the failure is swallowed below,
     * so apply still answers 200 and only a WARN marks the corpus silently missing its chunk.
     * {@code WorkflowIndexClosedIT} pins the invariant.
     */
    private void index(long tenant, WorkflowGraph g) {
        for (ExtractionSink sink : sinks) {
            try {
                sink.index(tenant, "workflow:" + g.name(), List.of(g.scope()), chunkBuilder.build(g));
            } catch (Exception e) {
                LOG.warnf(e, "workflow chunk indexing failed on sink %s", sink.name());
            }
        }
    }
}

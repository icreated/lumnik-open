package io.lumnik.hub.process;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.tenant.CallerBound;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.api.ApplyDoorSupport;
import io.lumnik.hub.api.ApplyScopeBoundary;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.entity.EntityDefinitionLock;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.JoinedWindows.WindowRead;
import io.lumnik.hub.entity.MetricJoiners;
import io.lumnik.hub.entity.TableScope;
import io.lumnik.hub.entity.UnreadableEntityException;
import io.lumnik.hub.manifest.HubYaml;
import io.lumnik.hub.metric.MetricDefinitionLock;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.process.MetricProcessFit.Fits;
import io.lumnik.hub.process.MetricProcessFit.Unfit;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.process.ProcessManifestStore.Watching;
import io.lumnik.hub.process.watch.ProcessWatchStore;
import io.lumnik.hub.process.watch.WatchTransition.Watch;
import io.lumnik.hub.sql.ManagedIndex.Spec;
import io.lumnik.hub.tenant.RequireTenant;
import io.lumnik.hub.unit.EntityUnits;
import io.lumnik.hub.unit.UnitWarnings;
import io.lumnik.hub.view.ViewFilter;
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

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Applies a kind:Process (notify) manifest: structural parse, then the honesty line at apply
 * time — the trigger table must be in the scope's SchemaCard <em>and able to fire</em>, and every
 * when-condition must be satisfiable (column exists; = value in the declared domain). A process
 * can never be declared on a condition that can never be true. Tenant from the auth context only.
 */
@CallerBound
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
    @Inject MetricStore metricStore;
    @Inject MetricWatchEvaluator evaluator;
    @Inject RowBaseline baseline;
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
     * table, its watch's {@code state} ({@code baselining}, {@code observing}, #2287) and, when its baseline failed or
     * an Entity's apply disabled it (#2304), the {@code reason}.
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

        JsonNode root = ApiErrors.orBadRequest(() -> parser.readTree(HubYaml.unambiguous(body)));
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
        SchemaCard.Table onCard = card.get().tables().stream()
                .filter(t -> t.name().equals(m.onTable())).findFirst().orElse(null);
        if (onCard == null) {
            return ApiErrors.badRequest(
                "spec.on.table '" + m.onTable() + "' is not in the '" + m.scope() + "' scope");
        }
        String cannotFire = cannotFire(tenant, m.onTable());
        if (cannotFire != null) {
            return ApiErrors.badRequest(cannotFire);
        }
        EntityManifest entity = matchIndexes.storedEntity(tenant, m.onTable()).orElse(null);
        // the units its columns hold, a column joined from a metric in its measure's (#2515); a table declares none.
        // #2541: in its Entity's owner's — a shared one's, the catalogue only: a row Process writes no unit of its own
        record Read(Vocabulary vocabulary, Map<String, UnitRef> units) {}
        Read read = entity == null ? new Read(Vocabulary.CATALOGUE, Map.of())
            : Jdbc.transaction(adminDs, "ProcessApplyResource.units", c -> {
                Vocabulary own = EntityUnits.vocabulary(c, entity);
                return new Read(own, EntityUnits.of(c, tenant, entity, own));
            });
        Vocabulary vocabulary = read.vocabulary();
        Map<String, UnitRef> units = read.units();
        SchemaCard.Table table = withComputedColumns(onCard, entity);
        List<Spec> wantedIndexes = entity == null ? List.of() : matchIndexes.wanted(entity);
        Optional<String> unindexable = matchIndexes.refusal(wantedIndexes)
            .or(() -> matchIndexes.reverseRefusal(entity == null ? List.of() : matchIndexes.reverse(entity)));
        if (unindexable.isPresent()) return ApiErrors.badRequest(unindexable.get());
        // the members its decision names (#2426): their Entity's view, in the same scope's card
        DecisionMembers named = m.members();
        SchemaCard.Table memberTable = null;
        if (named != null) {
            SchemaCard.Table memberCard = card.get().tables().stream()
                .filter(t -> t.name().equals(named.view())).findFirst().orElse(null);
            if (memberCard == null)
                return ApiErrors.badRequest("spec.emit.members.entity: " + named.entity() + " has no view in the '"
                    + m.scope() + "' scope (" + named.view() + ") — apply it in that scope, or run discovery");
            memberTable = withComputedColumns(memberCard, matchIndexes.storedEntity(tenant, named.view()).orElse(null));
        }
        SchemaCard.Table members = memberTable;
        // a when is the one-band case of a table (#2301): its band has no name, and its refusals keep their words
        StoredProcess p = ProcessManifestStore.stored(m, true);
        BandTable bands = p.table();
        // a Process holding its condition (#2435) may name, in its message, the instant the condition began
        SchemaCard.Table spoken = m.hold() == null ? table : heldSince(table);
        ApiErrors.checkOrBadRequest(() -> {
            ProcessConditionResolver.validateHold(m.hold(), table);
            for (int i = 0; i < bands.bands().size(); i++) {
                BandTable.Band band = bands.bands().get(i);
                String fields = bands.declared() ? "spec.bands[" + i + "].fields" : "spec.emit.fields";
                inBand(band, () -> {
                    ProcessConditionResolver.resolve(band.when(), table);
                    // #2483: two columns of known, different units — the numbers would be compared as they are
                    // its band's name locates it, as every other refusal of a band's lines (#2489)
                    UnitWarnings.refusal("when", band.when(), units, vocabulary).ifPresent(why -> {
                        throw new IllegalArgumentException(why);
                    });
                    ProcessConditionResolver.validateMessage(band.message(), spoken);
                    ProcessConditionResolver.validateFields(band.fields(), fields, table);
                });
            }
            if (bands.declared()) inBand(bands.otherwise(), () -> {
                ProcessConditionResolver.validateMessage(bands.otherwise().message(), table);
                ProcessConditionResolver.validateFields(bands.otherwise().fields(), "spec.default.fields", table);
            });
            ProcessConditionResolver.validateKey(m.emitKey(), table);
            ProcessConditionResolver.validateMembers(named, members, table);
            ProcessConditionResolver.validateHeldBy(m.heldBy(), table);
        });
        String unheld = heldByRefusal(tenant, m);
        if (unheld != null) return ApiErrors.badRequest(unheld);
        List<List<ViewFilter>> lines = bands.bands().stream()
            .map(band -> ProcessConditionResolver.resolve(band.when(), table)).toList();
        Map<String, MetricManifest> joined = entity == null ? Map.of() : joinedMetrics(tenant, entity);
        // the windows it reads (#2304), in the order it cites them: its roll is judged by them, its anchors start there
        RowRollFit.Fit rollFit = RowRollFit.of(m.roll(), entity, ProcessConsumer.Rule.of(p).readSources(), joined);
        if (rollFit.misfit().isPresent()) return ApiErrors.badRequest(rollFit.misfit().get().sentence());
        List<WindowRead> windows = rollFit.windows();
        // what the baseline is taken under (#2287): the table and the condition, by the real kind of each column; for a
        // table of bands, each band's name and lines in order, then the default's name (#2301)
        String fingerprint = bands.declared()
            ? RowWatchFingerprint.of(m.onTable(), bands.bands().stream().map(BandTable.Band::name).toList(), lines,
                bands.otherwise().name(), table)
            : RowWatchFingerprint.of(m.onTable(), lines.getFirst(), table, m.hold() != null);

        // what the apply warns of, read before its transaction: it depends on nothing the transaction writes, and the
        // transaction holds the watch that every live evaluation of this Process waits for
        boolean keyless = entity == null && Jdbc.transaction(adminDs, "ProcessApplyResource.rowIdentity", c -> {
            return RowIdentity.of(c, tenant, m.onTable(), false) == RowIdentity.ROW_VERSION;
        });
        // In one transaction (#2287): the scope-guarded write, the metric watch dropped (a Process that watched a metric
        // and now reads rows starts afresh, #2212), and the row watch — kept by an apply that changes nothing it is
        // taken under, a new silent baseline otherwise. granted().orElse(null): an empty Optional means unscoped.
        OnRows applied = Jdbc.transaction(adminDs, "ProcessApplyResource.applyOnRows", c -> {
            if (entity != null) {
                refuseAnEntityWrittenMeanwhile(c, tenant, entity, units, vocabulary);
                // #2412: judged against the stored definition, held: the card it was checked against above is refreshed
                // only after an Entity's apply commits, and may still list a column the view no longer returns
                RowColumnFit.of(p, entity.viewColumnSet()).ifPresent(gone -> {
                    throw new WebApplicationException(ApiErrors.badRequest(gone.sentence(m.onTable())));
                });
            }
            ApplyScopeBoundary.refuseUnlessApplied(store.upsert(c, tenant, m, body, ScopeGrants.granted().orElse(null)));
            // #2484: the units its conditions are written against, as its Entity declares them now — renewed by each apply;
            // a column it joins from a metric, in its measure's (#2515): the units it was checked against, held
            ProcessUnits.record(c, tenant, m.name(),
                entity == null ? Map.of() : ProcessUnits.snapshot(ProcessUnits.conditions(p), units, vocabulary));
            Watching stored = store.findWatching(c, tenant, m.name()).orElseThrow();   // the apply keeps the switch as it is
            UUID id = stored.id();
            ProcessWatchStore.drop(c, tenant, id);
            Optional<RowWatchStore.Watch> w = RowWatchStore.lock(c, tenant, id);
            boolean reset = w.isEmpty() || !fingerprint.equals(w.get().fingerprint());
            if (reset) RowWatchStore.reset(c, tenant, id, fingerprint, w.isEmpty() ? APPLIED : RULE_CHANGED);
            // a new baseline begins from the anchors now; one kept keeps its own, a window it starts reading at its
            // anchor now (#2304)
            MetricJoinWatch.anchorDoor(c, tenant, id, windows, w.map(RowWatchStore.Watch::anchors).orElse(List.of()),
                reset);
            return new OnRows(id, reset, stored.process().enabled());
        });
        if (applied.reset()) baselineNow(applied.id(), m.name());
        // The store writes raw JDBC, so nothing else records the apply (#1234).
        audit.record("Process", m.name(), "APPLY", Map.of(
            "scope", m.scope(), "table", m.onTable(), "manifest_sha256", AuditRecorder.sha256(body)));
        List<String> warnings = new ArrayList<>(stillDisabled(applied.enabled(), m.name()));
        if (keyless) warnings.add(RowIdentity.NO_KEY_WARNING);
        if (entity != null) warnings.addAll(matchIndexes.pendingAndBuild(entity, wantedIndexes));
        // #2476: a condition over a unit read per row and held to none, or over two units that differ, never refused
        for (int i = 0; i < bands.bands().size(); i++)
            warnings.addAll(UnitWarnings.of(bands.declared() ? "band " + bands.bands().get(i).name() + ": when" : "when",
                bands.bands().get(i).when(), units, vocabulary));   // as its refusal locates it (#2489)
        return Response.ok(new ApplyResult(m.name(), m.onTable(), null, m.emitType(), warnings)).build();
    }

    /**
     * The metrics {@code entity} joins, as this tenant reads them ({@link MetricJoinWatch#manifests}, as the watch reads
     * them); one it reads none of, or cannot parse, is left out: a column read of it is refused ({@link RowRollFit}).
     */
    private Map<String, MetricManifest> joinedMetrics(long tenant, EntityManifest entity) {
        return Jdbc.transaction(adminDs, "ProcessApplyResource.joinedMetrics", c -> {
            return MetricJoinWatch.manifests(c, metricStore, tenant, entity.metricJoins());
        });
    }

    /**
     * The card's table and the columns its Entity computes: those it joins from metrics (#2288) and its formulas (#2300).
     * A process reads them, as the Entity's view returns them. A card built from now on lists them already; one built
     * before, or a joined metric this tenant reads no definition of, leaves them off — they are added here, typed as the
     * view gives them, as the card types them.
     */
    private SchemaCard.Table withComputedColumns(SchemaCard.Table table, EntityManifest entity) {
        if (entity == null || entity.computedColumns().isEmpty()) return table;
        Map<String, String> types = Jdbc.transaction(adminDs, "ProcessApplyResource.viewTypes", c -> {
            return EntityViewCompiler.viewColumnTypes(c, entity.name());
        });
        List<SchemaCard.Column> columns = new ArrayList<>(table.columns());
        for (String column : entity.computedColumns())
            if (columns.stream().noneMatch(c -> c.name().equals(column)))
                // a duration is whole days, as the card types it (#2399); any other computed column a number
                columns.add(new SchemaCard.Column(column, types.getOrDefault(column,
                    entity.durations().containsKey(column) ? "integer" : "numeric"), column));
        return new SchemaCard.Table(table.name(), table.label(), columns, table.description(), table.points(),
            table.oneRow(), table.measures(), table.distributions(), table.across(), table.joined(),
            table.composed(), table.durations());
    }

    /**
     * The Entity's definition held shared until this write commits, then read again (#2288): an Entity apply holds it
     * exclusive until its commit, so a Process is never written over an Entity other than the one it was validated
     * against — its columns, its indexes, the joins its fan-out follows. A 409: applying again validates the new one.
     */
    private static void refuseAnEntityWrittenMeanwhile(Connection c, long tenant, EntityManifest read,
                                                       Map<String, UnitRef> units, Vocabulary vocabulary) {
        String name = read.name().toLowerCase(Locale.ROOT);
        EntityDefinitionLock.shared(c, name);
        if (!MetricJoiners.storedEntity(c, tenant, name).equals(Optional.of(read)))
            throw new WebApplicationException(ApiErrors.conflict("Entity " + read.name()
                + " was applied while this process was: apply the process again"));
        // #2515: and the metrics it joins, whose measures give their units to the columns joined: a metric's apply moving
        // one judges this Process once it is recorded, never before. One applied since its units were read (its
        // conditions were checked against them) is the Entity's case
        MetricDefinitionLock.sharedJoinedBy(c, read);
        if (!EntityUnits.of(c, tenant, read, vocabulary).equals(units))
            throw new WebApplicationException(ApiErrors.conflict("a metric Entity " + read.name()
                + " joins was applied while this process was: apply the process again"));
    }

    /** How deep a chain of parents is followed before it is taken for a cycle (#2425). */
    private static final int MAX_PARENTS = 32;

    /**
     * #2425: why {@code m}'s parent cannot hold it, or null. The parent is a Process of the tenant on the rows of an
     * Entity matched by one column — the value the child's {@code key} holds — and no chain of parents leads back to
     * {@code m}: two Processes holding each other would both stay silent.
     */
    private String heldByRefusal(long tenant, ProcessManifest m) {
        HeldBy h = m.heldBy();
        if (h == null) return null;
        return Jdbc.transaction(adminDs, "ProcessApplyResource.heldBy", c -> {
            String at = "spec.held_by.process: ";
            // a parent of another scope is none here, said as one that does not exist: nothing of it reaches the caller
            StoredProcess parent = store.findByName(c, tenant, h.process()).filter(p -> p.scope().equals(m.scope()))
                .orElse(null);
            if (parent == null)
                return at + "no Process " + h.process() + " in the '" + m.scope() + "' scope — apply the parent first";
            if (parent.onMetric() != null)
                return at + h.process() + " watches metric " + parent.onMetric() + " — a parent watches the rows of an Entity";
            EntityManifest entity = EntityViewCompiler.entityNameFromView(parent.onTable()) == null ? null
                : matchIndexes.storedEntity(tenant, parent.onTable()).orElse(null);
            if (entity == null)
                return at + h.process() + " watches " + parent.onTable() + ", not the rows of an Entity — a parent's row is "
                    + "found by its match key";
            if (entity.match() == null || entity.match().size() != 1)
                return at + h.process() + " watches Entity " + entity.name() + ", which is not matched by one column — "
                    + h.key() + " names one value";
            List<String> chain = new ArrayList<>(List.of(h.process()));
            for (StoredProcess p = parent; p != null && p.heldBy() != null && chain.size() <= MAX_PARENTS; ) {
                String next = p.heldBy().process();
                chain.add(next);
                if (next.equals(m.name()))
                    return at + "held by " + String.join(" → ", chain) + ": Processes holding one another would all stay "
                        + "silent";
                p = store.findByName(c, tenant, next).orElse(null);
            }
            return null;
        });
    }

    /** {@code check} on one band, its refusal prefixed with the band's name; a {@code when}'s band has none. */
    private static void inBand(BandTable.Band band, Runnable check) {
        try {
            check.run();
        } catch (IllegalArgumentException e) {
            if (band.name() == null) throw e;
            throw new IllegalArgumentException("band " + band.name() + ": " + e.getMessage(), e);
        }
    }

    /** A row Process applied: its id, whether its baseline starts again, and whether it is on. */
    private record OnRows(UUID id, boolean reset, boolean enabled) {}

    /** A Process on a metric applied: its id when its watch starts again and owes its recheck, else null; and whether it is on. */
    private record OnMetric(UUID recheck, boolean enabled) {}

    private static List<String> stillDisabled(boolean enabled, String name) {
        return enabled ? List.of() : List.of(ApplyDoorSupport.stillDisabled("process", name));
    }

    /**
     * A baseline the door has just started, taken before it answers when the table is small (#2287 review): a run
     * right after the apply is then evaluated, not absorbed into the starting point. Never the door's failure.
     */
    private void baselineNow(UUID process, String name) {
        try {
            baseline.takeNow(process);
        } catch (RuntimeException e) {
            LOG.warnf(e, "the baseline of process '%s' could not be taken at its door — the worker takes it", name);
        }
    }

    /** What a row Process's baseline says caused it (#2287). */
    private static final String APPLIED = "the process was applied";
    private static final String RULE_CHANGED = "the process's table or condition changed";

    /**
     * A Process on a metric (#2212, spec §6, §8). In one transaction: the fit (an unfit Process is refused and nothing
     * is stored), the scope-guarded write, and the baseline on the generation available now, with the recheck obligation
     * that covers a publish this snapshot did not see. The recheck runs once that transaction has committed; a failure
     * there is the sweep's, never the caller's. The publish lock is never taken.
     */
    private Response applyOnMetric(long tenant, ProcessManifest m, String body) {
        StoredProcess p = ProcessManifestStore.stored(m, true);
        OnMetric applied = Jdbc.transaction(adminDs, "ProcessApplyResource.applyOnMetric", c -> switch (
            fit.check(c, tenant, p, ScopeGrants::allows)) {
            case Unfit u -> throw new WebApplicationException(ApiErrors.badRequest(u.reason()));
            case Fits fits -> {
                // #2512: the units of the measures it compares, as its thresholds are written against them; ones that
                // moved since it last recorded them — it was suspended for it — start its watch again from a baseline,
                // never a comparison across the unit, whatever else changed
                List<ViewFilter> conds = fits.rule().conds();
                Map<String, UnitRef> units = ProcessUnits.snapshot(conds, fits.v());
                Vocabulary vocabulary = fits.v().e().vocabulary();   // its metric's owner's (#2541), as it is read
                boolean moved = ProcessUnits.recorded(c, tenant, m.name(), vocabulary)
                    .flatMap(was -> ProcessUnits.changed(conds, was, units, vocabulary)).isPresent();
                ApplyScopeBoundary.refuseUnlessApplied(
                    store.upsert(c, tenant, m, body, ScopeGrants.granted().orElse(null)));
                ProcessUnits.record(c, tenant, m.name(), units);
                Watching stored = store.findWatching(c, tenant, m.name()).orElseThrow();
                UUID id = stored.id();
                RowWatchStore.drop(c, tenant, id);   // on a metric, a Process reads no rows (#2287)
                boolean again = evaluator.reset(c, tenant, new Watching(id, p), fits, moved ? UNITS_MOVED : null);
                yield new OnMetric(again ? id : null, stored.process().enabled());
            }
        });
        audit.record("Process", m.name(), "APPLY", Map.of(
            "scope", m.scope(), "metric", m.onMetric(), "manifest_sha256", AuditRecorder.sha256(body)));
        if (applied.recheck() != null) recheck(tenant, applied.recheck(), m.name());
        return Response.ok(new ApplyResult(m.name(), null, m.onMetric(), m.emitType(),
            stillDisabled(applied.enabled(), m.name()))).build();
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
    private boolean enableOnMetric(long tenant, String name) {
        Enabled done = Jdbc.transaction(adminDs, "ProcessApplyResource.enableOnMetric", c -> {
            Watching w = store.findWatching(c, tenant, name).orElse(null);
            if (w == null) return Enabled.CHANGED;   // removed since the door asked
            if (w.process().onMetric() == null) return Enabled.CHANGED;   // applied on rows since the door asked
            requireHeld(w.process().scope());   // it may have moved since the door read it
            if (w.process().enabled()) return Enabled.ALREADY;
            if (!ProcessManifestStore.enableAsJudged(c, tenant, name, w.process().revision())) return Enabled.CHANGED;
            switch (fit.check(c, tenant, w.process())) {
                case Fits fits -> evaluator.reset(c, tenant, w, fits, ENABLED_AGAIN);
                case Unfit u -> evaluator.forget(c, tenant, w, ENABLED_AGAIN);
            }
            return new Enabled(true, w.id());
        });
        if (done.started() != null) recheck(tenant, done.started(), name);
        return done.asJudged();
    }

    /**
     * What an enable did. {@code asJudged} false: an apply, a switch or a removal changed the Process since it was read
     * (#2746), nothing was written, and the door judges it again. {@code started}: the Process that starts again, null when
     * it was enabled already.
     */
    private record Enabled(boolean asJudged, UUID started) {
        static final Enabled CHANGED = new Enabled(false, null);
        static final Enabled ALREADY = new Enabled(true, null);
    }

    /**
     * Enables a Process on rows (#2287): the changes made while it was off were never seen, so it starts again from a
     * new silent baseline under the fingerprint it had. One already enabled is left as it is.
     */
    private boolean enableOnRows(long tenant, String name) {
        Enabled done = Jdbc.transaction(adminDs, "ProcessApplyResource.enableOnRows", c -> {
            Watching w = store.findWatching(c, tenant, name).orElse(null);
            if (w == null) return Enabled.CHANGED;   // removed since the door asked
            if (w.process().onMetric() != null) return Enabled.CHANGED;   // applied on a metric since the door asked
            requireHeld(w.process().scope());   // it may have moved since the door read it
            if (w.process().enabled()) return Enabled.ALREADY;
            Optional<List<WindowRead>> windows = fittingWindows(c, tenant, w.process());
            if (!TableScope.carried(c, tenant, w.process().scope(), w.process().onTable()))
                throw new WebApplicationException(ApiErrors.conflict(TableScope.left(w.process().scope(), w.process().onTable())));
            // the Entity's lock first, then the row, as an Entity's delete takes them
            if (!ProcessManifestStore.enableAsJudged(c, tenant, name, w.process().revision())) return Enabled.CHANGED;
            Optional<RowWatchStore.Watch> watch = RowWatchStore.lock(c, tenant, w.id());
            RowWatchStore.reset(c, tenant, w.id(), watch.map(RowWatchStore.Watch::fingerprint).orElse(null), ENABLED_AGAIN);
            // what rolled while it was off is no new period for it: its baseline begins from the anchors now (#2304)
            windows.ifPresent(reads -> MetricJoinWatch.anchorDoor(c, tenant,
                w.id(), reads, watch.map(RowWatchStore.Watch::anchors).orElse(List.of()), true));
            return new Enabled(true, w.id());
        });
        if (done.started() != null) baselineNow(done.started(), name);
        return done.asJudged();
    }

    /** What a baseline taken at an enable says caused it. */
    private static final String ENABLED_AGAIN = "the process was enabled again";

    /** The cause of a watch started again by an apply over a measure whose unit moved (#2512). */
    private static final String UNITS_MOVED = "the unit of a column it compares changed";

    /**
     * #2304: the windows a row Process reads of its Entity as stored now, in the order it cites them, its roll judged to
     * fit them ({@link RowRollFit}) — one judgment, whose windows the enable's anchors start from. An Entity applied
     * while it was off may have made a column it reads a window, or taken its last one: a 409 with the apply door's
     * sentence, applying it again fits it. An Entity applied without a column it reads refuses it too, 409, until either
     * side brings them together again ({@link RowColumnFit}, #2412); and one that changed the unit of a column it
     * compares, until it is applied again in the new unit ({@link ProcessUnits}, #2484). The definition is held shared first, as the apply
     * door holds it, so an Entity apply never judges the Process disabled while this enables it over the definition before.
     *
     * <p>Empty for a Process on a table, which joins no window (its apply refused a roll). An Entity none stored — deleted,
     * its view with it (#2746) — refuses the enable, 409, as does a stored definition this hub cannot read, or one this
     * tenant does not read, another tenant's, whose applies judge only their owner's Processes: nothing is enabled
     * unjudged.
     */
    private Optional<List<WindowRead>> fittingWindows(Connection c, long tenant, StoredProcess p) {
        String entity = EntityViewCompiler.entityNameFromView(p.onTable());
        if (entity == null) return Optional.empty();
        EntityDefinitionLock.shared(c, entity);
        Optional<EntityManifest> stored;
        try {
            stored = MetricJoiners.readableEntity(c, tenant, entity);
        } catch (UnreadableEntityException unreadable) {
            // the parser's words quote the text it choked on: structure only; and who may apply it, never a name —
            // a tenant cannot apply a shared Entity
            throw new WebApplicationException(ApiErrors.conflict("process " + p.name() + " cannot be enabled: the stored "
                + "definition of its Entity cannot be read — its owner applies it again first, the hub's administrator "
                + "for a shared Entity"));
        }
        if (stored.isEmpty()) RowColumnFit.noEntity(c, tenant, entity, p.onTable()).ifPresent(why -> {
            throw new WebApplicationException(ApiErrors.conflict("process " + p.name() + " cannot be enabled: " + why));
        });
        return stored.map(m -> {
            // #2515: the metrics it joins held too, as the apply door holds them: a column joined from one is in its
            // measure's unit, which a metric's apply judges this Process by once it is enabled, never before
            MetricDefinitionLock.sharedJoinedBy(c, m);
            // #2412: a column it reads that the view no longer returns, first: its roll is judged on what it reads
            RowColumnFit.of(p, m.viewColumnSet()).ifPresent(gone -> {
                throw new WebApplicationException(ApiErrors.conflict("process " + p.name() + " cannot be enabled: "
                    + gone.sentence(p.onTable()) + RowColumnFit.GESTURE));
            });
            // #2484: a unit its conditions compare that changed while it was off; one applied before V151 has no record
            Vocabulary units = EntityUnits.vocabulary(c, m);   // its Entity's owner's (#2541)
            ProcessUnits.recorded(c, tenant, p.name(), units)
                .flatMap(recorded -> ProcessUnits.changed(p, recorded, EntityUnits.of(c, tenant, m, units), units))
                .ifPresent(changed -> {
                    throw new WebApplicationException(ApiErrors.conflict("process " + p.name() + " cannot be enabled: "
                        + "its condition compares " + changed.sentence() + RowUnitFit.GESTURE));
                });
            RowRollFit.Fit fit = RowRollFit.of(c, metricStore, tenant, p, m);
            fit.misfit().ifPresent(misfit -> {
                throw new WebApplicationException(ApiErrors.conflict("process " + p.name()
                    + " cannot be enabled until it is applied again: " + misfit.sentence()));
            });
            return fit.windows();
        });
    }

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
            // who may apply it again, never a name: a tenant cannot apply a shared Entity (as the enable door says)
            return "spec.on.table '" + onTable + "' is the view of an Entity whose stored definition cannot be read — its "
                + "owner applies it again first, the hub's administrator for a shared Entity";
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
            if (EntityViewCompiler.entityNameFromView(table) != null) {
                String why = cannotFireThrough(tenant, onTable, table, join);
                if (why != null) return why;
                continue;
            }
            if (!tables.emitsRowEvents(tenant, table)) {
                return "spec.on.table '" + onTable + "' joins " + table + ", which cannot fire: data.row.changed is born only on"
                    + " the tables a connector's row writer fills, so a change there would never re-evaluate the rows it reaches";
            }
        }
        for (var span : entity.spans().entrySet()) {   // #2439: a new reading changes the rows it covers
            String table = EntityViewCompiler.SCHEMA + "." + span.getValue().readings();
            if (!tables.emitsRowEvents(tenant, table)) {
                return "spec.on.table '" + onTable + "' spans " + span.getKey() + " over " + table + ", which cannot fire: "
                    + "data.row.changed is born only on the tables a connector's row writer fills, so a new reading would "
                    + "never re-evaluate the rows it covers";
            }
        }
        return null;
    }

    /** {@code table} with the instant a held condition began (#2435), a timestamp its message may name. */
    private static SchemaCard.Table heldSince(SchemaCard.Table table) {
        List<SchemaCard.Column> columns = new ArrayList<>(table.columns());
        columns.add(new SchemaCard.Column(ProcessConditionResolver.HELD_SINCE, "timestamp with time zone", "Held since"));
        return new SchemaCard.Table(table.name(), table.label(), columns, table.description(), table.points(),
            table.oneRow(), table.measures(), table.distributions(), table.across(), table.joined(),
            table.composed(), table.durations());
    }

    /**
     * #2438: a join of another Entity's view fires through that Entity's sources — when the join reads it by its match key
     * ({@link LookupReach#notThrough}) and each of its sources is a table a row writer fills. Null when it does.
     */
    private String cannotFireThrough(long tenant, String onTable, String view, EntityManifest.Join join) {
        EntityManifest other;
        try {
            other = matchIndexes.storedEntity(tenant, view).orElse(null);
        } catch (UnreadableEntityException unreadable) {
            return "spec.on.table '" + onTable + "' joins " + view + ", the view of an Entity whose stored definition cannot"
                + " be read — its owner applies it again first, the hub's administrator for a shared Entity";
        }
        if (other == null) return "spec.on.table '" + onTable + "' joins " + view + " — no Entity is stored under that view";
        Optional<String> notThrough = LookupReach.notThrough(other, join);
        if (notThrough.isPresent()) return "spec.on.table '" + onTable + "' joins " + view + notThrough.get();
        for (EntityManifest.Source src : other.sources()) {
            if (!tables.emitsRowEvents(tenant, src.fqn())) {
                return "spec.on.table '" + onTable + "' joins " + view + ", whose Entity fuses " + src.fqn() + ", which cannot"
                    + " fire: data.row.changed is born only on the tables a connector's row writer fills, so a change there"
                    + " would never re-evaluate the rows it reaches";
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
        Optional<String> scope;
        do {
            scope = store.findScope(tenant, name);
            Response refusal = refuseUnlessHeld(name, scope);
            if (refusal != null) return refusal;
        } while (!(body.enabled() ? enable(tenant, name) : store.disable(tenant, name, scope.get())));
        // Turning a process off silences what it sends: who did it is recorded (#1234).
        audit.record("Process", name, "UPDATE", Map.of("scope", scope.get(), "enabled", body.enabled()));
        return Response.ok(new EnabledResult(name, body.enabled())).build();
    }

    public record EnabledResult(String name, boolean enabled) {}

    /** Whether it was enabled as it was judged; false when it changed meanwhile, and is to be judged again. */
    private boolean enable(long tenant, String name) {
        return store.onMetric(tenant, name) ? enableOnMetric(tenant, name) : enableOnRows(tenant, name);
    }

    private static void requireHeld(String scope) {
        if (!ScopeGrants.allows(scope)) throw new WebApplicationException(ApiErrors.scopeNotGranted());
    }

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
        // a row Process's phase (#2287): baselining, then observing
        Map<UUID, RowWatchStore.Phased> phases = processes.stream().noneMatch(w -> w.process().onMetric() == null) ? Map.of()
            : store.rowPhases(tenant);
        Set<String> left = processes.stream().noneMatch(w -> w.process().onMetric() == null) ? Set.of()
            : store.outOfScope(tenant);
        Map<String, StoredMetric> invalid = processes.stream().noneMatch(w -> onEntity(w.process())) ? Map.of()
            : Jdbc.transaction(adminDs, "ProcessApplyResource.invalidMetrics", c -> {
                return MetricStore.invalid(c, tenant);
            });
        Map<String, Optional<EntityManifest>> entities = new HashMap<>();   // each read once, however many Processes watch it
        List<ProcessInfo> out = processes.stream()
                .map(w -> left.contains(w.process().name())
                        ? suspended(w.process(), TableScope.left(w.process().scope(), w.process().onTable()))
                    : w.process().onMetric() == null ? rowInfo(tenant, w.process(), phases.get(w.id()), invalid, entities)
                    : info(w.process(), watches.get(w.id())))
                .toList();
        return Response.ok(out).build();
    }

    /**
     * An enabled row Process that decides nothing, whatever its watch says: its table left its scope (#2729), or its
     * condition reads an invalid metric (#2870). Judged as it is listed, so it is never behind.
     */
    private static ProcessInfo suspended(StoredProcess p, String why) {
        return new ProcessInfo(p.name(), p.onTable(), p.onMetric(), p.emitType(), p.enabled(), "suspended", why);
    }

    private static boolean onEntity(StoredProcess p) {
        return p.enabled() && p.onMetric() == null && EntityViewCompiler.entityNameFromView(p.onTable()) != null;
    }

    private ProcessInfo rowInfo(long tenant, StoredProcess p, RowWatchStore.Phased phased, Map<String, StoredMetric> invalid,
                                Map<String, Optional<EntityManifest>> entities) {
        Optional<JoinedMetricInvalid> joined = invalid.isEmpty() || !onEntity(p) ? Optional.empty()
            : entities.computeIfAbsent(p.onTable(), view -> matchIndexes.storedEntity(tenant, view))
                .flatMap(entity -> JoinedMetricInvalid.of(p, entity, invalid));
        if (joined.isEmpty()) return info(p, phased);
        if (joined.get().decidesNothing()) return suspended(p, joined.get().reason());
        return info(p, phased == null || phased.reason() != null ? phased
            : new RowWatchStore.Phased(phased.phase(), joined.get().reason()));
    }

    private static ProcessInfo info(StoredProcess p, Watch w) {
        if (w == null) return new ProcessInfo(p.name(), p.onTable(), p.onMetric(), p.emitType(), p.enabled(), null, null);
        return new ProcessInfo(p.name(), p.onTable(), p.onMetric(), p.emitType(), p.enabled(),
            w.state().name().toLowerCase(Locale.ROOT), w.reason());
    }

    /**
     * A row Process (#2287): its phase, baselining or observing, and why its baseline failed if it did, or why an
     * Entity's apply disabled it (#2304).
     */
    private static ProcessInfo info(StoredProcess p, RowWatchStore.Phased phased) {
        return new ProcessInfo(p.name(), p.onTable(), p.onMetric(), p.emitType(), p.enabled(),
            phased == null ? null : phased.phase().name().toLowerCase(Locale.ROOT), phased == null ? null : phased.reason());
    }
}

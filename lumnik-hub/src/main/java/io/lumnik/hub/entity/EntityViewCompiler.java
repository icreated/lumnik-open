package io.lumnik.hub.entity;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.error.Throwables;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.text.Text;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.ask.SchemaCardRefresher;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.connector.mapping.writer.DynamicTableWriter;
import io.lumnik.hub.connector.mapping.writer.FileOrder;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.export.ExportUnitFit;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.MetricViewCompiler.MetricOutcome;
import io.lumnik.hub.metric.MetricWatermark;
import io.lumnik.hub.process.MetricJoinWatch;
import io.lumnik.hub.process.ProcessClockSweep;
import io.lumnik.hub.process.RowColumnFit;
import io.lumnik.hub.process.RowRollFit;
import io.lumnik.hub.process.RowUnitFit;
import io.lumnik.hub.process.RowWatchStore;
import io.lumnik.hub.search.mark.SearchProjectionMarkStore;
import io.lumnik.hub.sql.HubRelations;
import io.lumnik.hub.sql.JoinKeys;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.unit.UnitsStore;
import io.lumnik.hub.view.ColumnKind;
import io.lumnik.hub.workflow.WorkflowColumnFit;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

@ApplicationScoped
public class EntityViewCompiler {

  private static final Logger LOG = Logger.getLogger(EntityViewCompiler.class);

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

  @Inject EntityPlanCacheInvalidator planCaches;
  @Inject EntityManifestParser parser;
  @Inject Instance<SchemaCardRefresher> cards;
  @Inject MetricViewCompiler metrics;
  @Inject MetricStore metricStore;
  @Inject MetricRefreshStore refreshes;
  @Inject SearchProjectionMarkStore searchMarks;

  /** Test seams of {@link #reshape} (#1600): after the dependency walk, and after the views are dropped. */
  private volatile ConnectionWork afterWalk = c -> {};
  private volatile ConnectionWork afterDrops = c -> {};

  void afterWalk(ConnectionWork w) {
    afterWalk = w;
  }

  void afterDrops(ConnectionWork w) {
    afterDrops = w;
  }

  /**
   * Run DROP/CREATE/GRANT + manifest UPSERT atomically on the admin (BYPASSRLS) datasource,
   * refusing to overwrite a name whose stored scopes the caller's grants do not all reach.
   *
   * <p>{@code callerScopes} is an authorization predicate, not a filter ({@code null} = unscoped
   * caller, tenant-wide); {@link ScopeGuardedUpsert} says why the door's earlier check is not enough
   * on its own, and do not "simplify" this one away on the grounds that the door already asked.
   *
   * <p><b>Containment, not membership</b>, and a non-empty stored array — the SQL twin of
   * {@code ScopeGrants.allowsAll}, which this door asks rather than {@code allowsAny}: taking over a
   * manifest tagged {@code [clients, magasin]} while holding only {@code clients} publishes into
   * magasin. {@code '{}' <@ anything} is true, so the {@code cardinality} clause is what keeps a
   * scopeless manifest out of a bound caller's reach — the same rule that stops them creating one.
   *
   * <p><b>The guarded upsert runs FIRST, before the DDL.</b> Order inside one transaction is
   * invisible from outside — a refusal would roll the DROP/CREATE VIEW back either way — but taken
   * first it costs one statement instead of five, and does not take an ACCESS EXCLUSIVE lock on the
   * view name only to hand it straight back. The manifest row is not read by the view it compiles,
   * so nothing here depends on the old order.
   *
   * <p>The row is stamped with its owner ({@link ManifestOwner#of}), and another owner's row is
   * never rewritten: that is {@code NameTaken} (#2050).
   *
   * <p>The metrics over the entity follow it in the same transaction (#2150): their views are dropped before the
   * entity's, which they read, and each is compiled again over the new one, or left invalid with its reason; a metric
   * never refuses the entity.
   *
   * <p><b>Only the view and the rows.</b> It refreshes no schema card and does not register the entity in
   * {@link EntityRegistry}: the door does both ({@code EntityApplyResource}). A caller that applies through this method
   * alone, a test above all, leaves Ask and every registry reader blind to the entity until it does them itself
   * (#2157).
   */
  public ScopeGuardedUpsert apply(EntityManifest m, String yaml, Set<String> callerScopes, long tenant) {
    return applyReporting(m, yaml, callerScopes, tenant).outcome();
  }

  /**
   * What {@link #applyReporting} did: its outcome, and what became of each metric over the entity, in name order (none
   * when nothing was applied) — for the door's one card refresh ({@code SchemaCardRefresher#afterEntitiesChanged}) —
   * and the Workflows of other tenants it disabled, whose chunks the door clears (#2316), and the Processes, each recorded
   * in its tenant's trail (#2412). {@code readers}: the Entities reading this one at any depth whose rows it moved, whose
   * cards and Search indexes follow (#2728); the metrics over them are in {@code metrics}.
   */
  public record ApplyReport(ScopeGuardedUpsert outcome, List<MetricOutcome> metrics,
                            List<WorkflowColumnFit.Elsewhere> workflowsDisabled,
                            List<RowRollFit.Elsewhere> processesDisabled,
                            List<ExportUnitFit.Suspended> exportsSuspended,
                            List<StoredEntity> readers) {

    /** The metrics it turned invalid: valid before it, invalid after; one already invalid that stays so is not here. */
    public List<MetricOutcome.Invalidated> metricsInvalidated() {
      return metrics.stream().filter(MetricOutcome.Invalidated.class::isInstance).map(MetricOutcome.Invalidated.class::cast)
          .filter(MetricOutcome.Invalidated::wasValid).toList();
    }
  }

  /**
   * {@link #apply}, saying what became of the metrics over the entity: the door names the ones it turned invalid and
   * refreshes their cards with the entity's, in one pass. {@link #apply} alone refreshes no card.
   */
  public ApplyReport applyReporting(EntityManifest m, String yaml, Set<String> callerScopes, long tenant) {
    Caller caller = new Caller(callerScopes, tenant);
    Long owner = ManifestOwner.of(tenant);
    // what the transaction did, and to the metrics over the entity: returned with its commit, never collected aside
    record Done(ScopeGuardedUpsert outcome, List<MetricOutcome> metrics, List<WorkflowColumnFit.Elsewhere> disabled,
                List<RowRollFit.Elsewhere> processesDisabled, List<ExportUnitFit.Suspended> exportsSuspended,
                List<StoredEntity> readers) {}
    Done done;
    try {
      done = withReadersHeld("EntityViewCompiler.apply", m.name(), (c, held) -> {
        // #2545 review: first, the owner's units turn — an in-flight kind: Units apply commits before this compiles
        UnitsStore.readTurn(c, owner);
        // #669: a SearchIndex write validated against this definition holds the shared side until its
        // commit; rewriting the definition waits for it, so the re-check after this apply sees it.
        // #2288: an apply that draws an edge of the metric-join graph walks it under the graph's lock, taken first
        if (!m.metricJoins().isEmpty() || readsAnEntityView(m)) MetricJoiners.lockGraph(c);
        TreeMap<String, Integer> readers = lockWithReaders(c, m, held);   // #2728: whoever reads it, by depth
        String stored = storedYaml(c, List.of(m.name())).values().stream().findFirst().orElse(null);
        EntityManifest before = readable(stored);   // the definition this apply rewrites, read once before it does
        // The predicate reads the EXISTING row — which in a DO UPDATE is the one spelled with the
        // table name, `excluded` being the row we proposed.
        int upserted = Jdbc.update(c, "EntityViewCompiler.apply upsert",
            "INSERT INTO connector.entity_manifest (name, yaml_text, scopes, owner_tenant_id, view_form, view_form_at) VALUES (?, ?, ?, ?, " + VIEW_FORM + ", now()) "
            + "ON CONFLICT (name) DO UPDATE SET yaml_text = EXCLUDED.yaml_text, "
            + "scopes = EXCLUDED.scopes, view_form = EXCLUDED.view_form, view_form_at = now(), updated_at = now() "
            + "WHERE connector.entity_manifest.owner_tenant_id IS NOT DISTINCT FROM EXCLUDED.owner_tenant_id "
            + "AND (?::text[] IS NULL OR (connector.entity_manifest.scopes <@ ?::text[] "
            + "AND cardinality(connector.entity_manifest.scopes) > 0))",
            ps -> {
              ps.setString(1, m.name().toLowerCase(Locale.ROOT));
              ps.setString(2, yaml);
              ps.setArray(3, c.createArrayOf("text", m.scopes().toArray()));
              ManifestOwner.bind(ps, 4, owner);
              ScopeGuardedUpsert.bindGrants(ps, 5, callerScopes);
            });
        // Refused before any change: committing the empty transaction only releases the lock. The conflicting row is
        // locked by this transaction, so asking which predicate refused is not raced.
        if (upserted == 0) {
          return new Done(Jdbc.exists(c, "EntityViewCompiler.apply owner", "SELECT 1 FROM connector.entity_manifest "
              + "WHERE name = ? AND " + ManifestOwner.OWNED_ELSEWHERE, ps -> {
                ps.setString(1, m.name().toLowerCase(Locale.ROOT));
                ManifestOwner.bind(ps, 2, owner);
              }) ? new ScopeGuardedUpsert.NameTaken() : new ScopeGuardedUpsert.NameHeldOutOfScope(), List.of(), List.of(),
              List.of(), List.of(), List.of());
        }
        if (m.resolution() != null) forgetBlankIdentities(c, owner, m.name().toLowerCase(Locale.ROOT));   // #2789
        for (EntityManifest.Source src : m.sources()) preflight(c, m.scopes(), caller, src);
        for (EntityManifest.Join j : m.joins()) preflight(c, m.scopes(), caller, j);
        for (var span : m.spans().entrySet()) preflight(c, m.scopes(), caller, span.getKey(), span.getValue());
        MetricJoinSql.preflight(c, m, tenant, metricStore, callerScopes);
        // read once for the formulas' preflight and the compile: nothing between them changes what it reads (the
        // sources' types, the joined metrics' manifests and compute views). The metrics dropped below are over this
        // Entity, so none is joined by it (a cycle, refused above) nor its source (an Entity reads no metric's view);
        // the rest writes rows only. The preflight refused a joined metric without a compute view: nothing to keep.
        Sources sources = compileSources(c, m, Map.of(), Map.of());
        SourceUnits.requireConvertible(m, sources.vocabulary());   // #2540: in its owner's units, before any judgment
        // the sources' units compared in the owner's, as the compile reads them: the upsert above moved no owner
        Changes changes = changes(m, stored != null, before, sources.vocabulary());
        requireLatestByOrders(m, sources);   // #2410: before any judgment or reset — a refusal changes nothing
        requireConvertedAreNumbers(m, sources);   // #2480: the same
        EntityPreviousSql.preflight(m, sources);   // #2436: the same
        EntitySpanSql.preflight(m, sources);   // #2439: the same
        if (!m.formulas().isEmpty() || !m.durations().isEmpty()) EntityFormulaSql.preflight(c, tenant, m, sources);
        // #2304: a row Process of the caller's tenant whose roll this definition would leave unfit refuses it; another
        // tenant's is disabled; a disabled one is judged at its enable. Judged only when what makes a column a window
        // may change — the metric joins, the formulas, the durations (#2399; a metric's re-apply never changes a joined
        // column's nature) — or no Entity is stored: a Process outlives the Entity's delete
        boolean columnsMayMove = !changes.stored() || changes.metricJoins() || changes.formulas() || changes.durations()
            || changes.spans() || changes.sourceUnits();
        // #2412: the same rule for a column a row Process reads that the view would not return, judged first (its roll is
        // judged on what it reads), at every apply: one left blind before is refused too, and judging costs the watchers
        // of one view, no row
        RowRollFit.Judged reads = RowColumnFit.judge(c, m, tenant, callerScopes);
        reads.refusal().ifPresent(why -> {
          throw new ProcessColumnGoneException(why);
        });
        // #2484: and for a column a row Process compares whose unit this definition changes — its thresholds were written
        // in the old one, the unit the stored definition declares
        RowRollFit.Judged units = RowUnitFit.judge(c, m, before, tenant, callerScopes);
        units.refusal().ifPresent(why -> {
          throw new ProcessUnitChangedException(why);
        });
        RowRollFit.Judged rolls = columnsMayMove ? RowRollFit.judge(c, metricStore, m, tenant, callerScopes)
            : RowRollFit.Judged.NONE;
        rolls.refusal().ifPresent(why -> {
          throw new ProcessRollUnfitException(why);
        });
        // #2316: so does a Workflow of the caller's tenant whose status, key, order or due date this definition would join
        // from a metric or compute as a formula, or (#2412, at every apply) would not return; another tenant's is
        // disabled; a disabled one is judged at its enable
        WorkflowColumnFit.Judged watches = WorkflowColumnFit.judge(c, m, tenant, callerScopes);
        watches.refusal().ifPresent(why -> {
          throw new WorkflowWatchUnfitException(why);
        });
        // before any reset of the view's watches: each Process's row, then its watch, the order the Process doors take
        // them in (none holds this Entity's lock), never a watch before a row. A refusal after this rolls it back; the
        // resets below leave a disabled Process's watch, and its reason. One both judgments left unfit is disabled by the
        // first, with its reason: the second finds it no longer at the revision it judged, and skips it
        List<RowRollFit.Elsewhere> processesDisabled = new ArrayList<>(RowColumnFit.disable(c, reads.elsewhere()));
        processesDisabled.addAll(RowUnitFit.disable(c, units.elsewhere()));
        processesDisabled.addAll(RowRollFit.disable(c, rolls.elsewhere()));
        // #2485: and every Export reading a column whose unit it moved is suspended, until applied again
        List<ExportUnitFit.Suspended> exportsSuspended = ExportUnitFit.suspend(c, m, before, tenant);
        List<WorkflowColumnFit.Elsewhere> disabled = WorkflowColumnFit.disable(c, watches.elsewhere());
        requestJoinableResults(c, m, tenant);
        if (changes.metricJoins()) metricJoinsChanged(c, m, sources,
            changes.stored() ? "the Entity's metric join changed" : "the Entity was applied again");
        else changes.restart().ifPresent(cause ->
            RowWatchStore.resetAllOn(c, null, VIEW_PREFIX + m.name().toLowerCase(Locale.ROOT), cause));
        Compiled compiled = readers.isEmpty() ? new Compiled(compileAlone(c, m, sources), List.of(), List.of())
            : compileUnderReaders(c, m, sources, readers, caller, before == null || !accepted(before).equals(accepted(m)));
        List<MetricOutcome> outcomes = new ArrayList<>(metrics.recompileOver(c, m, compiled.over(),
            MetricViewCompiler.Recompilation.SEMANTIC));
        outcomes.addAll(compiled.readersMetrics());
        return new Done(new ScopeGuardedUpsert.Applied(), List.copyOf(outcomes), disabled, processesDisabled,
            exportsSuspended, compiled.readers());
      });
    } catch (RuntimeException e) {
      // 42P01 (undefined_table) naming one of the manifest's OWN source tables is the
      // fresh-install story (connectors never run) — translate it for the door. A
      // missing INTERNAL relation (entity_manifest, a migration fault) must stay a
      // loud 500: a "run your connectors" 409 there would be a lie. The preflight's own
      // refusals carry no cause and leave as they are.
      String line = undefinedTableLine(e);
      if (line != null && namesASourceTable(m, line)) {
        throw new MissingSourceTableException(line, e);
      }
      throw e;
    }
    // Committed, and outside every transaction: plans prepared on the old view go (#1338). Nothing past the commit may
    // roll the apply back or fail it — the recycle is best-effort and never throws.
    // The metrics compiled again need none: only readonly and ask read their views, and they keep no plan (#1594).
    if (done.outcome() instanceof ScopeGuardedUpsert.Applied) {
      planCaches.afterEntityApplied(m.name());
      if (!done.readers().isEmpty()) planCaches.afterEntitiesRebuilt(done.readers().stream().map(e -> e.manifest().name()).toList());
      logMetrics(done.metrics(), "entity " + m.name() + " applied");
    }
    return new ApplyReport(done.outcome(), done.metrics(), done.disabled(), done.processesDisabled(),
        done.exportsSuspended(), done.readers());
  }

  // ── #2728: an Entity read by others ────────────────────────────────────────────────────────────────────────────

  /** A stored Entity and its definition as written. */
  public record StoredEntity(EntityManifest manifest, String yaml) {}

  /**
   * What the compilation of an Entity under its readers did: the metrics over it, dropped; the readers whose rows it
   * moved; and what became of the metrics over those.
   */
  private record Compiled(List<StoredMetric> over, List<StoredEntity> readers, List<MetricOutcome> readersMetrics) {}

  /** A reader applied between the walk that names the locks and the locks: the transaction starts over. */
  private static final class ReadersMoved extends RuntimeException {}

  private static final int READER_ATTEMPTS = 3;

  /** Work in a transaction that is to hold, exclusive, the definition of each of {@code readers} too. */
  @FunctionalInterface
  private interface UnderReaders<T> {
    T run(Connection c, Set<String> readers) throws SQLException;
  }

  /**
   * {@code work} in one transaction, given the Entities reading {@code entity}'s view as the catalogue names them before
   * any lock: the definitions are locked in name order, so all of them are to be known first. Once {@code entity} is
   * held none can be added (a reader's apply holds it shared), so {@code work} walks again and starts over when one was
   * added in between ({@link #lockWithReaders}).
   */
  private <T> T withReadersHeld(String context, String entity, UnderReaders<T> work) {
    for (int attempt = 1; ; attempt++) {
      try {
        return Jdbc.transaction(adminDs, context, (Jdbc.TxFunction<T>) c -> work.run(c, readersOf(c, entity).keySet()));
      } catch (ReadersMoved moved) {
        if (attempt == READER_ATTEMPTS)
          throw new EntityReadException("other Entities reading " + entity + " are being applied: apply it again");
      }
    }
  }

  /**
   * {@link #lockDefinitions}, and exclusive the definitions of {@code readers}, shared those they read; then every
   * reader, by name, with its depth. Their manifests' rows are held too, before any view is: an evaluation of a row
   * Process holds the row of the Entity it reads, then reads its view on another connection, where no deadlock would
   * be seen.
   */
  private TreeMap<String, Integer> lockWithReaders(Connection c, EntityManifest m, Set<String> readers) {
    TreeMap<String, Boolean> locks = locksUnder(c, m, readers);
    takeDefinitions(c, locks);
    TreeMap<String, Integer> now = readersHeld(c, m.name(), readers);
    // one applied again in between may read another Entity: its lock was not taken in its turn
    if (!locks.keySet().containsAll(locksUnder(c, m, now.keySet()).keySet())) throw new ReadersMoved();
    if (!now.isEmpty()) {
      Set<String> rows = new TreeSet<>(now.keySet());
      rows.add(m.name().toLowerCase(Locale.ROOT));
      for (String name : rows)
        Jdbc.exists(c, "EntityViewCompiler.holdReader", "SELECT 1 FROM connector.entity_manifest WHERE name = ? FOR UPDATE",
            ps -> ps.setString(1, name));
    }
    return now;
  }

  private TreeMap<String, Boolean> locksUnder(Connection c, EntityManifest m, Set<String> readers) {
    TreeMap<String, Boolean> locks = definitionLocks(m);
    storedYaml(c, readers).forEach((name, yaml) -> {
      EntityManifest reader = readable(yaml);
      if (reader != null) definitionLocks(reader).forEach((read, exclusive) -> locks.merge(read, exclusive, Boolean::logicalOr));
      locks.put(name, true);
    });
    return locks;
  }

  private static TreeMap<String, Integer> readersHeld(Connection c, String entity, Set<String> held) {
    TreeMap<String, Integer> now = readersOf(c, entity);
    if (!held.containsAll(now.keySet())) throw new ReadersMoved();
    return now;
  }

  /** The stored Entities whose views read {@code entity}'s, at any depth (1: directly), by lower-case name. */
  private static TreeMap<String, Integer> readersOf(Connection c, String entity) {
    TreeMap<String, Integer> depths = new TreeMap<>();
    for (Dependent d : viewsOver(c, entity)) {
      String name = entityNameFromView(d.view());
      if (name != null) depths.merge(name, d.depth(), Math::max);
    }
    depths.keySet().retainAll(storedYaml(c, depths.keySet()).keySet());
    return depths;
  }

  private static List<Dependent> viewsOver(Connection c, String entity) {
    return dependents(c, SCHEMA, "v_" + entity.toLowerCase(Locale.ROOT), columnTypesOf(c, viewName(entity)).keySet());
  }

  /** The view dropped and created, nothing reading it but the metrics over it, dropped first; those are returned. */
  private List<StoredMetric> compileAlone(Connection c, EntityManifest m, Sources sources) throws SQLException {
    List<StoredMetric> over = metrics.dropOver(c, m.name());
    execute(c, buildStatements(m, sources));
    requirePointsAreNumbers(c, m);
    return over;
  }

  /**
   * The view of {@code m} under the Entities reading it (#2728), which PostgreSQL does not let go. Of the same columns
   * and types, it is replaced in place, and every view built on it stays. Else, as {@link #reshape} does, the readers'
   * views are dropped, this one made, and theirs compiled again over it, in this transaction; one that no longer compiles
   * refuses the apply ({@link EntityReadException}).
   *
   * <p>A definition that selects what it did leaves the readers alone. Any other may move their rows with no run to say
   * so: the metrics over them take a new version, as those over {@code m} do, and the row Processes on them read the
   * rows again, nothing forgotten. #2720: one that only accepts, or no longer accepts, rows without a key moves no row, but
   * what every figure over it may say of its trust: the metrics are computed again.
   */
  private Compiled compileUnderReaders(Connection c, EntityManifest m, Sources sources, TreeMap<String, Integer> readers,
                                       Caller caller, boolean acceptanceMoved) throws SQLException {
    Map<String, String> yaml = storedYaml(c, readers.keySet());
    Map<String, EntityManifest> parsed = new HashMap<>();
    for (String name : readers.keySet()) {
      EntityManifest reader = readable(yaml.get(name));
      if (reader == null) throw brokenReader(c, m, name, List.of(), "this hub cannot read its definition", caller);
      parsed.put(name, reader);
    }
    requireReadersWithinScopes(c, m, readers, parsed, caller);
    // before any view: a sweep of a Process's subjects holds its watch, then reads the view on another connection
    for (String name : readers.keySet()) RowWatchStore.holdAllOn(c, VIEW_PREFIX + name);
    Joined joined = Joined.of(c, parsed);   // before any metric's view goes
    String was = definitionOf(c, m.name());
    Map<String, Map<String, String>> keys = new HashMap<>();   // the type of each reader's match columns
    parsed.forEach((name, reader) -> keys.put(name, matchTypes(c, reader)));
    List<StoredMetric> over;
    List<MetricOutcome> readersMetrics = new ArrayList<>();
    if (replaceInPlace(c, m, sources)) {
      requirePointsAreNumbers(c, m);
      over = metrics.dropOver(c, m.name());
      boolean same = was.equals(definitionOf(c, m.name()));
      if (same && !acceptanceMoved) return new Compiled(over, List.of(), List.of());
      for (String name : byDepth(readers)) {
        try {
          requireStillCompilable(c, parsed.get(name), joined);
        } catch (RuntimeException e) {
          RuntimeException refused = refusal(c, m, parsed.get(name), e, caller);
          throw refused == null ? e : refused;
        }
      }
      for (String name : readers.keySet())
        readersMetrics.addAll(metrics.recompileOver(c, parsed.get(name), metrics.dropOver(c, name),
            MetricViewCompiler.Recompilation.SEMANTIC));
      if (same) return new Compiled(over, List.of(), List.copyOf(readersMetrics));   // no row moved: no Process reads again
    } else {
      List<String> foreign = viewsOver(c, m.name()).stream().filter(d -> !madeByTheHub(c, d)).map(Dependent::named).toList();
      if (!foreign.isEmpty())
        throw new EntityReadException(String.join(", ", foreign) + " read" + (foreign.size() == 1 ? "s" : "") + " entity "
            + m.name() + " and the hub did not make " + (foreign.size() == 1 ? "it" : "them") + ": drop "
            + (foreign.size() == 1 ? "it" : "them") + ", then apply the entity again");
      List<List<StoredMetric>> dropped = new ArrayList<>();
      readersMetrics.addAll(rebuild(c, readers, parsed, tx -> dropped.add(compileAlone(tx, m, sources)),
          MetricViewCompiler.Recompilation.SEMANTIC, (reader, failure) -> refusal(c, m, reader, failure, caller)).metrics());
      over = dropped.getFirst();
    }
    long event = ProcessClockSweep.tick(Instant.now());
    for (String name : readers.keySet()) {
      // a subject is the text of its match columns: of another type, every row would be a new one, and decided again
      if (keys.get(name).equals(matchTypes(c, parsed.get(name))))
        RowWatchStore.replayAllOn(c, null, VIEW_PREFIX + name, "an Entity it reads was applied again", event);
      else RowWatchStore.resetAllOn(c, null, VIEW_PREFIX + name, "the type of the Entity's match key changed");
    }
    return new Compiled(over, readers.keySet().stream().map(n -> new StoredEntity(parsed.get(n), yaml.get(n))).toList(),
        List.copyOf(readersMetrics));
  }

  /** Which sources of {@code m} accept rows without a key (#2720), in their order. */
  private static List<Boolean> accepted(EntityManifest m) {
    return m.sources().stream().map(EntityManifest.Source::acceptsRowsWithoutKey).toList();
  }

  /**
   * {@link #requireWithinScopes}' rule from the other side: an Entity reading this one carries only scopes this one does,
   * or its readers would go on seeing rows this definition takes out of their scope. A dropped view that would not go
   * was all that held it before #2728.
   */
  private static void requireReadersWithinScopes(Connection c, EntityManifest m, Map<String, Integer> readers,
                                                 Map<String, EntityManifest> parsed, Caller caller) {
    readers.forEach((name, depth) -> {
      List<String> left = parsed.get(name).scopes().stream().filter(s -> !m.scopes().contains(s)).toList();
      if (depth != 1 || left.isEmpty()) return;
      if (caller.anotherTenants(c, name)) throw readElsewhere(c, m.name(), name, "this definition leaves a scope it is read in");
      throw new EntityReadException(caller.sees(c, name, parsed.get(name).scopes())
          ? "entity " + m.name() + " is read by " + parsed.get(name).name() + " in scope " + String.join(", ", left)
              + ", which this definition leaves. Apply " + parsed.get(name).name() + " without it first"
          : "an Entity you do not see reads " + m.name() + " in a scope this definition leaves: an integrator holding"
              + " every scope must apply it");
    });
  }

  private static Map<String, String> matchTypes(Connection c, EntityManifest m) {
    if (m.match() == null) return Map.of();   // resolved: a subject is its identity
    Map<String, String> types = columnTypesOf(c, viewName(m.name()));
    types.keySet().retainAll(m.match());
    return types;
  }

  private static List<String> byDepth(Map<String, Integer> readers) {
    return readers.keySet().stream().sorted(Comparator.comparing((String n) -> readers.get(n))).toList();
  }

  /**
   * What an Entity's own apply asks of what it reads, asked again of one read anew over another definition (#2728): its
   * columns there, none a metric's or a formula's, and of a type its conversions, windows and formulas read — a view may
   * compile over a text and fail at each read.
   */
  private void requireStillCompilable(Connection c, EntityManifest m, Joined joined) {
    requireColumnsThere(c, m);
    Long owner = owner(c, m.name());
    long tenant = owner == null ? DeploymentTenancy.HUBADMIN_TENANT : owner;
    MetricJoinSql.refuseMetricValuesReadThrough(c, m, tenant);
    Sources sources = joined.sources(c, m);
    for (EntityManifest.MetricJoin j : m.metricJoins()) {
      Map<String, String> types = joined.metrics().getOrDefault(j.metric(), Map.of());
      if (types.isEmpty()) continue;   // an invalid metric: nothing to compare, its join reads absent already
      j.on().forEach((key, column) -> MetricJoiners.kindsDiffer(key, types.get(key), column, fusedType(m, sources, column))
          .ifPresent(why -> {
            throw new MetricJoinRefusedException("joins: metric '" + j.metric() + "': " + why);
          }));
    }
    SourceUnits.requireConvertible(m, sources.vocabulary());
    requireLatestByOrders(m, sources);
    requireConvertedAreNumbers(m, sources);
    EntityPreviousSql.preflight(m, sources);
    EntitySpanSql.preflight(m, sources);
    if (!m.formulas().isEmpty() || !m.durations().isEmpty()) EntityFormulaSql.preflight(c, tenant, m, sources);
  }

  /**
   * #2288: what each view joining a metric read, and the types of the metrics joined, before their views go: a metric over
   * an Entity of the walk is compiled again only after every view, so those built on it read its types as they were.
   */
  private record Joined(Map<String, Map<String, String>> views, Map<String, Map<String, String>> metrics) {

    static Joined of(Connection c, Map<String, EntityManifest> entities) {
      Joined joined = new Joined(new HashMap<>(), new HashMap<>());
      entities.forEach((name, m) -> {
        if (m.metricJoins().isEmpty()) return;
        joined.views.put(name, columnTypesOf(c, viewName(name)));
        for (EntityManifest.MetricJoin j : m.metricJoins())
          joined.metrics.put(j.metric(), columnTypesOf(c, MetricCompiler.computeViewName(j.metric())));
      });
      return joined;
    }

    Sources sources(Connection c, EntityManifest m) {
      return compileSources(c, m, views.getOrDefault(m.name().toLowerCase(Locale.ROOT), Map.of()), metrics);
    }
  }

  /** What {@code entity}'s view selects, as PostgreSQL writes it. */
  private static String definitionOf(Connection c, String entity) {
    return Jdbc.query(c, "EntityViewCompiler.definitionOf", "SELECT pg_catalog.pg_get_viewdef(pg_catalog.to_regclass(?))",
        ps -> ps.setString(1, viewName(entity)), rs -> String.valueOf(rs.getString(1))).getFirst();
  }

  /** {@code invalid_table_definition}: a replaced view must keep its columns, their order and their types. */
  private static final String NOT_THE_SAME_COLUMNS = "42P16";

  /** Replaces the view of {@code m} when it keeps its columns and their types: whether it did. */
  private boolean replaceInPlace(Connection c, EntityManifest m, Sources sources) throws SQLException {
    requireCompilable(m);
    Set<String> had = columnTypesOf(c, viewName(m.name())).keySet();
    Savepoint before = c.setSavepoint();
    try (Statement st = c.createStatement()) {
      st.execute("CREATE OR REPLACE VIEW " + viewName(m.name()) + " WITH (security_invoker = true) AS " + viewBody(m, sources));
    } catch (SQLException e) {
      if (!NOT_THE_SAME_COLUMNS.equals(e.getSQLState())) throw e;
      c.rollback(before);
      return false;
    }
    c.releaseSavepoint(before);
    execute(c, grantStatements(viewName(m.name()), GRANT_TAG));
    return !had.isEmpty();
  }

  /** {@link #replaceInPlace} over the tables as they are; a joined metric that is invalid has no types of its own: those the view has. */
  private boolean compiledAgainInPlace(Connection c, EntityManifest m) throws SQLException {
    return replaceInPlace(c, m, compileSources(c, m, columnTypesOf(c, viewName(m.name())), Map.of()));
  }

  private static void execute(Connection c, List<String> statements) throws SQLException {
    try (Statement st = c.createStatement()) {
      for (String sql : statements) st.execute(sql);
    }
  }

  /** A stored Entity's view, or a stored metric's: what an apply compiles again. */
  private static boolean madeByTheHub(Connection c, Dependent d) {
    if (d.materialized()) return false;
    String entity = entityNameFromView(d.view());
    if (entity != null) return !storedYaml(c, List.of(entity)).isEmpty();
    String metric = MetricCompiler.metricOfView(d.view());
    return metric != null && !storedMetricEntities(c, List.of(metric)).isEmpty();
  }

  /** What a reader that failed to compile over {@code m} is answered as, or null for a failure that is no refusal. */
  private static RuntimeException refusal(Connection c, EntityManifest m, EntityManifest reader, Exception failure, Caller caller) {
    String state = Jdbc.sqlStateOf(failure);
    boolean databases = state != null && (state.startsWith("42") || state.startsWith("22"));
    if (state != null && !databases) return null;   // a lock, a lost connection: no word on the definition
    boolean said = state == null && failure.getCause() == null && Text.present(failure.getMessage());
    if (!databases && !said) return null;           // a defect surfaces
    return brokenReader(c, m, reader.name(), reader.scopes(), said ? failure.getMessage() : "its view does not compile over it", caller);
  }

  /**
   * A shared Entity read by a tenant's: the operator, who holds every scope, is told so and not the name, which is that
   * tenant's; the hub's log has it.
   */
  private static EntityReadException readElsewhere(Connection c, String entity, String reader, String why) {
    LOG.infof("entity %s not changed: tenant %d's entity %s reads it, and %s", entity, owner(c, reader), reader, why);
    return new EntityReadException("an Entity of a tenant reads " + entity + ", and "
        + why + ". That tenant is to apply or delete it first; the hub's log names both");
  }

  private static EntityReadException brokenReader(Connection c, EntityManifest m, String reader, List<String> scopes,
                                                  String why, Caller caller) {
    if (caller.anotherTenants(c, reader)) {
      LOG.infof("entity %s not changed, its reader %s: %s", m.name(), reader, why);   // may name that tenant's columns and formulas
      return readElsewhere(c, m.name(), reader, "this definition would break it");
    }
    return new EntityReadException(caller.sees(c, reader, scopes)
        ? "entity " + m.name() + " is read by " + reader + ", which this definition would break: " + why + ". Apply "
            + reader + " without it first"
        : "an Entity you do not see reads " + m.name() + ", and this definition would break it: an integrator holding"
            + " every scope must apply it");
  }

  /**
   * #2288: a joined metric whose current results were computed before their points carried a key (V122) is read as
   * absent; the join asks for results it can read, for every tenant the metric serves.
   */
  private void requestJoinableResults(Connection c, EntityManifest m, long tenant) {
    for (EntityManifest.MetricJoin j : m.metricJoins()) {
      if (!Jdbc.exists(c, "EntityViewCompiler.unjoinable", "SELECT 1 FROM core.metric_generation WHERE metric = ? "
          + "AND current AND NOT joinable", ps -> ps.setString(1, j.metric()))) continue;
      metricStore.find(c, tenant, j.metric())
          .ifPresent(stored -> refreshes.requestUniverse(c, j.metric(), stored.owner(), stored.definitionVersion(), "apply"));
    }
  }

  /**
   * What an apply changes of the stored Entity: its metric joins, formulas, durations and match key, whether one was
   * stored, which row of a source takes part (#2410: {@code latest_by}), and where its columns come from (#2858).
   */
  private record Changes(boolean metricJoins, boolean formulas, boolean durations, boolean match, boolean stored,
                         boolean latestBy, boolean spans, boolean sourceUnits, boolean read) {

    /** Why each row Process on the view starts again, silently: the first change that moves what a row reads; or none. */
    Optional<String> restart() {
      // #2292: another match key changes what every subject of the view is, a baseline's read position included
      if (match) return Optional.of(stored ? "the Entity's match key changed" : "the Entity was applied again");
      // #2300: another formula changes what a row reads, as another metric join does (a new Entity is reset above)
      if (formulas) return Optional.of("the Entity's formula changed");
      if (durations) return Optional.of("the Entity's duration changed");   // #2399
      if (spans) return Optional.of("the Entity's span changed");   // #2439
      // #2410: another latest_by: another row of a source is the subject's; #2436: or another previous
      if (latestBy) return Optional.of("the Entity's latest_by or previous changed");
      // #2488: a source's other unit rescales every value of a column it converts
      if (sourceUnits) return Optional.of("the Entity's source units changed");
      // #2858: another source, or another column of one, is another value under the same name
      if (read) return Optional.of("what the Entity reads changed");
      return Optional.empty();
    }
  }

  /**
   * What {@code m} changes of the stored Entity ({@code before}, read before this apply rewrites it; null when it cannot
   * be read). An Entity not {@code stored} (new, or deleted and applied again) changes its match key: a row Process left
   * on its view watches subjects of another one.
   */
  private Changes changes(EntityManifest m, boolean stored, EntityManifest before, Vocabulary units) {
    if (!stored)
      return new Changes(!m.metricJoins().isEmpty(), !m.formulas().isEmpty(), !m.durations().isEmpty(), true, false,
          !latestBys(m).isEmpty(), !m.spans().isEmpty(), m.sources().stream().anyMatch(s -> !s.units().isEmpty()), true);
    if (before == null)
      return new Changes(true, true, true, true, true, true, true, true, true);   // a definition this hub cannot read: whatever it held, the apply changes it
    // a resolution: entity has no match (null): two of them change no match key
    return new Changes(!m.metricJoins().equals(before.metricJoins()), !writtenFormulas(m).equals(writtenFormulas(before)),
        !m.durations().equals(before.durations()), !Objects.equals(m.match(), before.match()), true,
        !latestBys(m).equals(latestBys(before)), !m.spans().equals(before.spans()),
        !sameSourceUnits(m, before, units), !sameRead(m, before, units));
  }

  /**
   * #2858: whether the values of the columns both definitions give come from the same places: each source's table and what it
   * maps to them, in their order, which says whose value shows; what each table join brings of them; what the manifest says
   * of a column that moves its value, or when it is one; the zone. A column added or dropped is none of it (an apply that
   * drops one a Process reads is refused), nor a label, nor a point, which no row holds.
   */
  private static boolean sameRead(EntityManifest m, EntityManifest before, Vocabulary units) {
    Set<String> columns = given(m);
    columns.retainAll(given(before));
    return read(m, columns).equals(read(before, columns)) && columns.stream().allMatch(column -> {
      String now = convertedUnit(m, column), was = convertedUnit(before, column);
      return now == null || was == null || UnitRef.same(now, was, units);   // from none to one: the source's units changed
    });
  }

  private static List<Object> read(EntityManifest m, Set<String> columns) {
    Map<String, Object> said = new HashMap<>();
    m.columns().forEach((column, meta) -> {
      if (meta == null || !columns.contains(column)) return;   // a bare key says nothing
      String attested = meta.validFor() == null ? null : meta.validFor() + " " + meta.observedAt();
      List<Object> says = Arrays.asList(meta.prefer(), Boolean.FALSE.equals(meta.conflicts()) ? false : null, attested);
      if (says.stream().anyMatch(Objects::nonNull)) said.put(column, says);
    });
    return Arrays.asList(m.sources().stream().map(s -> List.of(s.table(), among(columns, s.map()))).toList(),
        m.joins().stream().filter(j -> !among(columns, j.map()).isEmpty())
            .map(j -> List.of(j.table(), j.from(), j.to(), among(columns, j.map()))).toList(), said, m.sqlZone());
  }

  /** The unit the sources' values of {@code column} are converted into; null when none declares its own. */
  private static String convertedUnit(EntityManifest m, String column) {
    EntityManifest.ColumnMeta meta = m.columns().get(column);
    return meta != null && m.sources().stream().anyMatch(s -> s.units().containsKey(column)) ? meta.unit() : null;
  }

  /** The entries of {@code map}, physical to canonical, that give one of {@code columns}. */
  private static Map<String, String> among(Set<String> columns, Map<String, String> map) {
    return map.entrySet().stream().filter(e -> columns.contains(e.getValue())).collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  /** The columns {@code m}'s sources and table joins give its rows. */
  private static Set<String> given(EntityManifest m) {
    return Stream.concat(m.sources().stream().map(EntityManifest.Source::map), m.joins().stream().map(EntityManifest.Join::map))
        .flatMap(map -> map.values().stream()).collect(Collectors.toSet());
  }

  /**
   * #2488: whether each source of {@code m} declares the units {@code before}'s did, source by source and by meaning
   * ({@code lb} and {@code lbs} are one, and an owner's {@code tonneau} and {@code tonneaux}, #2540) — another one
   * rescales every value of a column it converts.
   */
  private static boolean sameSourceUnits(EntityManifest m, EntityManifest before, Vocabulary units) {
    if (m.sources().size() != before.sources().size()) return false;
    for (int i = 0; i < m.sources().size(); i++) {
      Map<String, String> now = m.sources().get(i).units(), was = before.sources().get(i).units();
      if (!now.keySet().equals(was.keySet())) return false;
      for (Map.Entry<String, String> e : now.entrySet())
        if (!UnitRef.same(e.getValue(), was.get(e.getKey()), units)) return false;
    }
    return true;
  }

  /** {@code yaml}, a stored definition, as this hub reads it; null when none is stored, or it cannot be read. */
  private EntityManifest readable(String yaml) {
    if (yaml == null) return null;
    try {
      return parser.parse(yaml);
    } catch (IllegalArgumentException unreadable) {
      return null;
    }
  }

  /**
   * #2410: each source that keeps its latest row only, by table, with the column it orders by — and #2436 the window
   * it keeps a reading before it by.
   */
  private static Map<String, List<String>> latestBys(EntityManifest m) {
    Map<String, List<String>> by = new HashMap<>();
    for (EntityManifest.Source s : m.sources())
      if (s.latestBy() != null) by.put(s.table(), Arrays.asList(s.latestBy(), s.previous()));
    return by;
  }

  /** Each formula by name as its tree is written, with its unit: the same tree in other spacing is the same formula. */
  private static Map<String, List<String>> writtenFormulas(EntityManifest m) {
    Map<String, List<String>> written = new HashMap<>();
    m.formulas().forEach((name, f) -> written.put(name, Arrays.asList(MetricCompiler.written(f.expr()), f.unit())));
    return written;
  }

  /**
   * #2288: what the Entity's view returns changed for every row Process on it (a metric join added, removed or
   * changed): each takes a new baseline, silently, in this transaction; what arrives meanwhile parks, so nothing is
   * lost. The joins' memory is filled again from each tenant's current result: the next publication is compared with
   * it, as the baselines read it.
   */
  private static void metricJoinsChanged(Connection c, EntityManifest m, Sources sources, String cause) {
    String name = m.name().toLowerCase(Locale.ROOT);
    RowWatchStore.resetAllOn(c, null, VIEW_PREFIX + name, cause);
    MetricJoinWatch.refill(c, name, m.metricJoins(), sources.manifests());
  }

  /** Whether {@code m} reads another Entity's view, as a source or a lookup. */
  static boolean readsAnEntityView(EntityManifest m) {
    return Stream.concat(m.sources().stream().map(EntityManifest.Source::table), m.joins().stream().map(EntityManifest.Join::table))
        .anyMatch(t -> entityNameFromView(SCHEMA + "." + t) != null);
  }

  /**
   * The entity's own definition lock, exclusive, and the shared one of each Entity whose view it reads (#2042), all in
   * name order — the order {@link #reshape} takes them in, so the two never wait on each other in a cycle.
   */
  private static void lockDefinitions(Connection c, EntityManifest m) {
    takeDefinitions(c, definitionLocks(m));
  }

  /** {@link #lockDefinitions}'s locks, by name — true for exclusive — in name order. */
  private static TreeMap<String, Boolean> definitionLocks(EntityManifest m) {
    TreeMap<String, Boolean> locks = new TreeMap<>();
    Stream.concat(m.sources().stream().map(EntityManifest.Source::table), m.joins().stream().map(EntityManifest.Join::table))
        .map(t -> entityNameFromView(SCHEMA + "." + t)).filter(Objects::nonNull)
        .forEach(n -> locks.put(n.toLowerCase(Locale.ROOT), false));
    locks.put(m.name().toLowerCase(Locale.ROOT), true);
    return locks;
  }

  private static void takeDefinitions(Connection c, Map<String, Boolean> locks) {
    locks.forEach((name, exclusive) -> {
      if (exclusive) EntityDefinitionLock.exclusive(c, name);
      else EntityDefinitionLock.shared(c, name);
    });
  }

  /** The first line of the first {@code 42P01} (undefined_table) in the cause chain, or null. */
  static String undefinedTableLine(Throwable failure) {
    for (Throwable t : Throwables.causeChain(failure)) {
      if (t instanceof SQLException sql && "42P01".equals(sql.getSQLState())) {
        return firstLine(sql.getMessage());
      }
    }
    return null;
  }

  /** Work on a transaction's own connection: {@link #delete}'s {@code extra}, {@link #reshape}'s {@code ddl}. */
  @FunctionalInterface
  public interface ConnectionWork {
    void run(Connection c) throws SQLException;
  }

  /**
   * The inverse of {@link #apply}: DROP the entity's view and remove its manifest row, atomically
   * on the admin (BYPASSRLS) datasource. {@code DROP VIEW IF EXISTS} is idempotent, so a
   * half-applied entity (row present, view already gone) still deletes cleanly. Plus {@code extra}
   * (may be null), run on this SAME connection before commit — for
   * a caller with its own write that must land in the exact same transaction as the drop (design
   * §4 row 6: {@code EntityWriteResource.delete} purging every tenant's SearchIndex over this
   * entity). Before this overload existed, that purge ran in its own, separately-committed
   * transaction on the admin datasource (which is JTA-disabled — never enlisted in any surrounding
   * one), ahead of this method's own commit: a review of this PR (#709) found the window that left —
   * a purge already landed with the entity's view/manifest row not actually dropped yet if this
   * method's own DROP/DELETE then failed. {@code extra} now runs inside the same
   * commit-or-rollback boundary, closing it for real rather than narrowing it.
   *
   * <p>Only the Entity this tenant would own by applying it ({@link ManifestOwner#of}, #2050), asked by the DELETE itself
   * under the definition lock: false, and nothing dropped, when another owner's holds the name.
   *
   * <p>The metrics over it go invalid in the same transaction, "entity deleted", their views dropped first (#2150).
   *
   * <p><b>Only the view and the rows.</b> It refreshes no schema card and does not remove the entity from
   * {@link EntityRegistry}: the door does both ({@code EntityWriteResource}).
   */
  public boolean delete(long tenant, String name, ConnectionWork extra) {
    return deleteReporting(tenant, name, extra).isPresent();
  }

  /**
   * What a delete left behind it: the metrics over the entity, all invalid, for the door's one card refresh; and the row
   * Processes and the Workflows on its view, of any tenant, that it disabled (#2746), for each one's tenant's trail.
   */
  public record Deleted(List<MetricOutcome> metrics, List<RowRollFit.Elsewhere> processesDisabled,
                        List<WorkflowColumnFit.Elsewhere> workflowsDisabled) {}

  /** {@link #delete}, saying what became of what read the entity; empty when nothing was deleted. {@link #delete} alone refreshes no card. */
  public Optional<Deleted> deleteReporting(long tenant, String name, ConnectionWork extra) {
    return deleteReporting(tenant, name, null, extra);
  }

  /**
   * {@link #deleteReporting(long, String, ConnectionWork)} for a caller of {@code callerScopes} (null: every scope): an
   * Entity others read is not deleted ({@link EntityReadException}, #2728), naming those the caller sees.
   */
  public Optional<Deleted> deleteReporting(long tenant, String name, Set<String> callerScopes, ConnectionWork extra) {
    // returned with the commit; empty when nothing was deleted
    Optional<Deleted> deleted = Jdbc.transaction(adminDs, "EntityViewCompiler.delete", c -> {
      EntityDefinitionLock.exclusive(c, name);
      int removed = Jdbc.update(c, "EntityViewCompiler.delete manifest row",
          "DELETE FROM connector.entity_manifest WHERE name = ? AND " + ManifestOwner.OWNED_BY, ps -> {
            ps.setString(1, name.toLowerCase(Locale.ROOT));
            ManifestOwner.bind(ps, 2, ManifestOwner.of(tenant));
          });
      if (removed == 0) return Optional.empty();
      requireUnread(c, name, new Caller(callerScopes, tenant));
      // before the view goes, in the order an apply takes them: each Process's row, then its watch (#2746)
      List<RowRollFit.Elsewhere> processes = RowColumnFit.viewGone(c, name, tenant);
      List<WorkflowColumnFit.Elsewhere> workflows = WorkflowColumnFit.viewGone(c, name, tenant);
      List<MetricOutcome> invalidated = metrics.invalidateOver(c, metrics.dropOver(c, name), "entity deleted");
      MetricJoinWatch.forget(c, name);
      Jdbc.update(c, "EntityViewCompiler.delete drop view", "DROP VIEW IF EXISTS " + viewName(name), ps -> {});
      if (extra != null) extra.run(c);
      return Optional.of(new Deleted(invalidated, processes, workflows));
    });
    deleted.ifPresent(d -> logMetrics(d.metrics(), "entity " + name + " deleted"));
    return deleted;
  }

  /** #2728: no other Entity reads {@code name}'s view directly; under its definition lock, which a reader's apply shares. */
  private void requireUnread(Connection c, String name, Caller caller) {
    List<String> direct = readersOf(c, name).entrySet().stream().filter(e -> e.getValue() == 1).map(Map.Entry::getKey).toList();
    if (direct.isEmpty()) return;
    for (String reader : direct)
      if (caller.anotherTenants(c, reader)) throw readElsewhere(c, name, reader, "a delete would leave it nothing to read");
    Map<String, EntityManifest> readers = new HashMap<>();
    storedYaml(c, direct).forEach((reader, yaml) -> readers.put(reader, readable(yaml)));
    // one this hub cannot read is named as stored, to a caller of every scope: its scopes are not known
    List<String> seen = direct.stream().filter(r -> readers.get(r) == null ? caller.grants() == null
        : caller.sees(c, r, readers.get(r).scopes())).map(r -> readers.get(r) == null ? r : readers.get(r).name()).toList();
    throw new EntityReadException("entity " + name + " is read by " + (seen.isEmpty() ? "an Entity you do not see"
        : String.join(", ", seen) + (seen.size() < direct.size() ? " and an Entity you do not see" : ""))
        + (seen.size() < direct.size() ? ": an integrator holding every scope must delete it"
        : ": delete " + (seen.size() == 1 ? "it" : "them") + " first, or apply " + (seen.size() == 1 ? "it" : "them") + " without it"));
  }

  /** A view the walk found: schema-qualified as the catalog names it, and its depth (1 = it reads the columns). */
  private record Dependent(String view, int depth, boolean materialized) {

    /** How a refusal names it: the gesture differs ({@code DROP VIEW} / {@code DROP MATERIALIZED VIEW}). */
    String named() {
      return (materialized ? "materialized view " : "view ") + view;
    }
  }

  /**
   * Runs {@code ddl}, a change of {@code columns}' types on {@code schema.table} (the ingestion writer's widening),
   * with every view that reads them taken care of (#1600, docs/superpowers/specs/2026-10-27-widen-under-view-design.md).
   *
   * <ol>
   *   <li>Every dependent at any depth is classified first. One whose name is exactly an entity's view, for a stored
   *       manifest, is the entity's; one whose name is a metric's view, or a materialised metric's compute view
   *       (#2156), for a stored metric over one of those entities, is the metric's (#2150); any other refuses the
   *       change, named, before any lock or DDL.</li>
   *   <li>The entity locks are taken by name, and the manifests read again under them, on this connection: an apply in
   *       progress holds the same lock until its commit, so the committed definition is the one compiled — never this
   *       instance's cached copy. A manifest gone (a concurrent delete) took its view with it: skipped. Then, entity by
   *       entity, the lock of every metric over it, in name order, the order every other path keeps.</li>
   *   <li>The metric views dropped, then the entity views deepest first, {@code ddl}, the entity views compiled again
   *       shallowest first — compiled, not re-created as they were: a fused column's type follows its sources'. Last,
   *       each metric over them compiled again, or left invalid with its reason: a metric never refuses the change.</li>
   * </ol>
   *
   * {@code ddl} must be a compatible widening: the metrics over the rebuilt entities keep their definition version
   * (#2156) and get no new {@code core.metric_definition} row, so a change that could alter how a value reads must take
   * the apply's (semantic) path, which bumps it. Except one an earlier hub compiled by other rules: a new version.
   *
   * <p>One {@link Jdbc#transaction(Connection, String, Jdbc.TxFunction)} on {@code c}, the caller's admin connection,
   * which must be in autocommit. Never a second connection from the pool while the caller holds one — that shape
   * starves the admin pool under concurrent widenings (the reason {@code DynamicTableWriter.createSchema} keeps one
   * connection). A view that appears after the walk makes {@code ddl} fail (0A000): rolled back, and the next run walks
   * again.
   *
   * @return what was rebuilt, for {@link #afterRebuilt} — which the caller runs once it has given {@code c} back: the
   *         cards are read on the admin pool too.
   */
  public Rebuilt reshape(Connection c, String schema, String table, Collection<String> columns, ConnectionWork ddl) {
    return Jdbc.transaction(c, "EntityViewCompiler.reshape", tx -> {
      List<Dependent> walk = dependents(tx, schema, table, columns);
      Map<String, String> stored = storedYaml(tx, walk.stream().map(d -> entityNameFromView(d.view()))
          .filter(Objects::nonNull).toList());
      Map<String, String> metricEntity = storedMetricEntities(tx, walk.stream()
          .map(d -> MetricCompiler.metricOfView(d.view())).filter(Objects::nonNull).toList());
      Map<String, Integer> depthByEntity = new TreeMap<>();
      List<Dependent> foreign = new ArrayList<>();
      for (Dependent d : walk) {
        String name = entityNameFromView(d.view());
        String metric = MetricCompiler.metricOfView(d.view());
        String overEntity = metric == null ? null : metricEntity.get(metric);
        if (name != null && stored.containsKey(name)) depthByEntity.merge(name, d.depth(), Math::max);
        // a metric over an entity this change rebuilds; over any other, the hub would never compile it again here, and a
        // materialized view under its name is never the hub's (its DROP VIEW would fail, 42809, at every run)
        else if (overEntity == null || !stored.containsKey(overEntity) || d.materialized()) foreign.add(d);
      }
      if (!foreign.isEmpty()) {
        throw new ConfigValidationException(schema + "." + table + ": " + String.join(", ", columns)
            + " cannot widen — " + foreign.stream().map(Dependent::named).collect(Collectors.joining(", "))
            + " read" + (foreign.size() == 1 ? "s" : "") + " it and the hub did not make "
            + (foreign.size() == 1 ? "it" : "them") + ". Drop " + (foreign.size() == 1 ? "it" : "them")
            + ", then run the connector again.");
      }
      afterWalk.run(tx);
      for (String name : depthByEntity.keySet()) EntityDefinitionLock.exclusive(tx, name);
      Map<String, String> locked = storedYaml(tx, depthByEntity.keySet());
      Map<String, EntityManifest> parsed = new HashMap<>();
      locked.forEach((name, yaml) -> parsed.put(name, parser.parse(yaml)));
      return rebuild(tx, depthByEntity, parsed, ddl, MetricViewCompiler.Recompilation.REPRESENTATIONAL, (m, e) -> null);
    });
  }

  /**
   * How an Entity knows a row of a table it reads: the values its view partitions the table by, as SQL over its bare columns.
   *
   * @param latestBy the column whose greatest value makes a row its key's current one, null for none
   */
  public record RowKey(List<String> columns, String latestBy) {}

  /**
   * Each way {@code m} knows the rows of {@code table} (#2856): as a source, by its match key or its identity; as a lookup, by the
   * key its join compares; as a span's readings, by their row and their instant.
   */
  public static List<RowKey> keysOver(Connection c, EntityManifest m, String table) {
    if (!List.of(tables(m)).contains(table)) return List.of();
    Sources sources = sources(c, m);
    List<RowKey> keys = new ArrayList<>();
    for (EntityManifest.Source s : m.sources()) {
      if (!table.equals(s.table())) continue;
      List<String> key = m.resolution() != null ? List.of(m.resolution().physicalIdentityColumn(s))
          : m.match().stream().map(col -> sourceColumn(m, s, col)).filter(Objects::nonNull).toList();
      if (!key.isEmpty()) keys.add(new RowKey(key.stream().map(col -> quoteIdent(col)).toList(),
          s.latestBy() == null ? null : quoteIdent(s.latestBy())));
    }
    for (EntityManifest.Join j : m.joins()) {
      if (table.equals(j.table())) keys.add(new RowKey(List.of(lookupToKey(m, sources, j)), null));
    }
    for (EntityManifest.Span s : m.spans().values()) {
      if (table.equals(s.readings())) keys.add(new RowKey(List.of(quoteIdent(s.readingColumn()), quoteIdent(s.at())), null));
    }
    return keys;
  }

  /**
   * Runs {@code ddl}, which adds the hub's own columns to {@code schema.table}, then compiles again, in place, each Entity's
   * view that reads it: the same columns, so what is built on them stays (#2856). No row reads otherwise yet, so nothing is
   * told. The definitions are locked before the table, in name order, as every other path does. On {@code c}, the caller's
   * admin connection, in autocommit.
   */
  public void recompileOver(Connection c, String schema, String table, ConnectionWork ddl) {
    Jdbc.transaction(c, "EntityViewCompiler.recompileOver", tx -> {
      Set<String> names = new TreeSet<>();
      for (Dependent d : dependents(tx, schema, table, List.of("id"))) {   // every reader orders by it, a span's readings too
        String name = entityNameFromView(d.view());
        if (d.depth() == 1 && name != null) names.add(name);
      }
      for (String name : names) EntityDefinitionLock.exclusive(tx, name);
      Map<String, String> stored = storedYaml(tx, names);   // read again under the locks: a name with no manifest is not ours
      ddl.run(tx);
      for (String name : names) {
        if (!stored.containsKey(name)) continue;
        Savepoint before = tx.setSavepoint();
        String why = null;
        try {
          if (!compiledAgainInPlace(tx, parser.parse(stored.get(name)))) why = "its view has other columns";
        } catch (SQLException | RuntimeException e) {   // one that no longer compiles must not keep the connector from its table
          tx.rollback(before);
          why = String.valueOf(e.getMessage());
        }
        if (why != null) LOG.warnf("%s.%s: the view of entity %s could not be compiled again in place (%s), and tells the current row by "
            + "its run until the entity is applied again", schema, table, name, why);
      }
      return null;
    });
  }

  /** What a failure to compile an Entity's view again is thrown as; null for the failure itself. */
  @FunctionalInterface
  private interface Refusal {
    RuntimeException of(EntityManifest m, Exception failure);
  }

  /**
   * The views of {@code parsed}, by name, dropped deepest first with those of the metrics over them, {@code ddl}, and the
   * views compiled again shallowest first, then the metrics: {@link #reshape}'s third step, in its transaction, which
   * holds their definitions. A name of {@code depthByEntity} that {@code parsed} lacks was deleted meanwhile.
   */
  private Rebuilt rebuild(Connection tx, Map<String, Integer> depthByEntity, Map<String, EntityManifest> parsed,
                          ConnectionWork ddl, MetricViewCompiler.Recompilation kind, Refusal refusal) throws SQLException {
      Joined joined = Joined.of(tx, parsed);
      Map<String, List<StoredMetric>> over = new HashMap<>();
      // the entities in name order (depthByEntity is sorted), so their metrics' locks follow it too
      for (String name : depthByEntity.keySet())
        if (parsed.containsKey(name)) over.put(name, metrics.dropOver(tx, name));
      List<String> deepestFirst = depthByEntity.keySet().stream()
          .sorted(Comparator.comparing((String n) -> depthByEntity.get(n)).reversed()).toList();
      for (String name : deepestFirst) {
        Jdbc.update(tx, "EntityViewCompiler.reshape drop view", "DROP VIEW IF EXISTS " + viewName(name), ps -> {});
      }
      afterDrops.run(tx);
      ddl.run(tx);
      List<EntityManifest> rebuilt = new ArrayList<>();
      for (String name : deepestFirst.reversed()) {
        EntityManifest m = parsed.get(name);
        if (m == null) continue;   // deleted meanwhile: its view went with it
        requireIngested(tx, m);   // a manifest stored before #2003 is not rebuilt over a hub table
        Savepoint before = tx.setSavepoint();   // a refusal asks the database who may be named
        try {
          // a widening keeps a number one, and a column where it was
          if (kind == MetricViewCompiler.Recompilation.SEMANTIC) requireStillCompilable(tx, m, joined);
          execute(tx, buildStatements(m, joined.sources(tx, m)));
          if (kind == MetricViewCompiler.Recompilation.SEMANTIC) requirePointsAreNumbers(tx, m);
        } catch (RuntimeException | SQLException e) {
          try {
            tx.rollback(before);
          } catch (SQLException gone) {
            e.addSuppressed(gone);
            throw e;
          }
          RuntimeException refused = refusal.of(m, e);
          if (refused != null) throw refused;
          throw e;
        }
        tx.releaseSavepoint(before);
        rebuilt.add(m);
      }
      // after every entity view: a metric over an entity built on another's reads the rebuilt one
      List<MetricOutcome> recompiled = new ArrayList<>();
      for (EntityManifest m : rebuilt)
        recompiled.addAll(metrics.recompileOver(tx, m, over.get(m.name().toLowerCase(Locale.ROOT)), kind));
      return new Rebuilt(List.copyOf(rebuilt), List.copyOf(recompiled));
  }

  /** Every column {@code m} reads of another Entity's view is there still, by name (#2728): the database names one only. */
  private static void requireColumnsThere(Connection c, EntityManifest m) {
    Map<String, Set<String>> read = new TreeMap<>();
    for (EntityManifest.Source s : m.sources()) read.computeIfAbsent(s.table(), t -> new TreeSet<>()).addAll(s.map().keySet());
    for (EntityManifest.Join j : m.joins()) read.computeIfAbsent(j.table(), t -> new TreeSet<>()).addAll(j.columnsRead());
    for (EntityManifest.Span s : m.spans().values()) read.computeIfAbsent(s.readings(), t -> new TreeSet<>()).addAll(s.columnsRead());
    read.forEach((table, columns) -> {
      if (entityNameFromView(SCHEMA + "." + table) == null) return;
      columns.removeAll(columnTypesOf(c, SCHEMA + "." + quoteIdent(table)).keySet());
      if (!columns.isEmpty()) throw new EntityReadException("it reads " + String.join(", ", columns) + " there");
    });
  }

  /** What {@link #reshape} rebuilt, for {@link #afterRebuilt}: the entities, then what became of the metrics over them. */
  public record Rebuilt(List<EntityManifest> entities, List<MetricOutcome> metrics) {}

  /**
   * After each {@link #reshape} committed and its connection is back, best-effort: the plan caches once for the
   * entities, then the cards. A metric compiled again needs no recycle: only readonly and ask read its view, and they
   * keep no server-side plan (#1594).
   */
  public void afterRebuilt(List<Rebuilt> reshapes) {
    List<EntityManifest> rebuilt = reshapes.stream().flatMap(r -> r.entities().stream()).toList();
    if (rebuilt.isEmpty()) return;
    planCaches.afterEntitiesRebuilt(rebuilt.stream().map(EntityManifest::name).toList());
    List<MetricOutcome> outcomes = reshapes.stream().flatMap(r -> r.metrics().stream()).toList();
    logMetrics(outcomes, "a widening rebuilt its entities");
    // one pass for the entities and the metrics over them: no door follows this system event
    try {
      cards.get().afterEntitiesChanged(rebuilt.stream().map(EntityManifest::name).toList(), null,
          rebuilt.stream().flatMap(m -> m.scopes().stream()).distinct().toList(), outcomes);
    } catch (RuntimeException e) {
      LOG.warnf(e, "entities %s rebuilt around a widening, but their cards could not be refreshed",
          rebuilt.stream().map(EntityManifest::name).toList());
    }
  }

  /**
   * What an entity event committed did to its metrics, for the log: a recompiled one says nothing, an invalid one why.
   * Their cards are refreshed with the entity's, in the one pass after the event (the door's, or {@link #afterRebuilt}).
   */
  private static void logMetrics(List<MetricOutcome> outcomes, String cause) {
    for (MetricOutcome metric : outcomes)
      if (metric instanceof MetricOutcome.Invalidated i)
        LOG.infof("%s: metric %s is invalid: %s", cause, i.name(), i.reason());
  }

  /**
   * The views and materialized views reading {@code columns} of the table, then those reading them, at any depth.
   * Deduplicated on (view, depth), never on paths: a lattice of views has exponentially many paths, and enumerating
   * them was a denial of service. No acyclic chain is longer than the database has views, so that count — a real
   * bound, not a cap — ends the walk even on a cycle (which the hub never makes).
   */
  private static List<Dependent> dependents(Connection c, String schema, String table, Collection<String> columns) {
    String edge = "JOIN pg_catalog.pg_rewrite rw ON rw.oid = d.objid "
        + "JOIN pg_catalog.pg_class v ON v.oid = rw.ev_class AND v.relkind IN ('v', 'm') ";
    String canonical = "d.refclassid = 'pg_catalog.pg_class'::regclass "
        + "AND d.classid = 'pg_catalog.pg_rewrite'::regclass AND d.deptype = 'n'";
    return Jdbc.query(c, "EntityViewCompiler.dependents",
        "WITH RECURSIVE dep(oid, depth) AS ("
      + "  SELECT v.oid, 1 FROM pg_catalog.pg_class tc "
      + "  JOIN pg_catalog.pg_namespace tns ON tns.oid = tc.relnamespace AND tns.nspname = ? "
      + "  JOIN pg_catalog.pg_attribute a ON a.attrelid = tc.oid AND a.attname = ANY (?) "
      + "  JOIN pg_catalog.pg_depend d ON d.refobjid = tc.oid AND d.refobjsubid = a.attnum AND " + canonical + " "
      + edge + "AND v.oid <> tc.oid WHERE tc.relname = ? "
      + "  UNION "
      + "  SELECT v.oid, dep.depth + 1 FROM dep "
      + "  JOIN pg_catalog.pg_depend d ON d.refobjid = dep.oid AND " + canonical + " "
      + edge + "AND v.oid <> dep.oid "
      + "  WHERE dep.depth < (SELECT count(*) FROM pg_catalog.pg_class WHERE relkind IN ('v', 'm'))) "
      + "SELECT n.nspname || '.' || r.relname, max(dep.depth), r.relkind = 'm' FROM dep "
      + "JOIN pg_catalog.pg_class r ON r.oid = dep.oid JOIN pg_catalog.pg_namespace n ON n.oid = r.relnamespace "
      + "GROUP BY 1, 3 ORDER BY 2, 1",
        ps -> {
          ps.setString(1, schema);
          ps.setArray(2, c.createArrayOf("text", columns.toArray()));
          ps.setString(3, table);
        },
        rs -> new Dependent(rs.getString(1), rs.getInt(2), rs.getBoolean(3)));
  }

  /** The stored YAML of each of {@code names} (lower-case) that has a manifest row, read on {@code c}. */
  private static Map<String, String> storedYaml(Connection c, Collection<String> names) {
    if (names.isEmpty()) return Map.of();
    Map<String, String> out = new HashMap<>();
    Jdbc.query(c, "EntityViewCompiler.storedYaml",
        "SELECT name, yaml_text FROM connector.entity_manifest WHERE name = ANY (?)",
        ps -> ps.setArray(1, c.createArrayOf("text", names.stream().map(n -> n.toLowerCase(Locale.ROOT)).toArray())),
        rs -> out.put(rs.getString(1), rs.getString(2)));
    return out;
  }

  /**
   * The entity each of {@code names} is over, lower-case as {@link #storedYaml}'s keys, for the stored metrics only;
   * read on {@code c}, under no lock: the walk's classification.
   */
  private static Map<String, String> storedMetricEntities(Connection c, Collection<String> names) {
    if (names.isEmpty()) return Map.of();
    Map<String, String> out = new HashMap<>();
    Jdbc.query(c, "EntityViewCompiler.storedMetricEntities",
        "SELECT name, lower(entity) FROM core.metric_manifest WHERE name = ANY (?)",
        ps -> ps.setArray(1, c.createArrayOf("text", names.toArray())),
        rs -> out.put(rs.getString(1), rs.getString(2)));
    return out;
  }

  /** Names the lookup's physical columns once each; LIMIT 0 reads nothing but keeps the relation locked to commit. */
  static String preflightSql(EntityManifest.Join j) {
    return preflightSql(j.table(), j.columnsRead());
  }

  /** The same probe for a source: every mapped physical column, once. */
  static String preflightSql(EntityManifest.Source s) {
    return preflightSql(s.table(), s.map().keySet());
  }

  private static String preflightSql(String table, Collection<String> cols) {
    return "SELECT " + cols.stream().map(c -> quoteIdent(c)).collect(Collectors.joining(", "))
        + " FROM " + SCHEMA + "." + quoteIdent(table) + " LIMIT 0";
  }

  private void preflight(Connection c, List<String> scopes, Caller caller, EntityManifest.Source s) throws SQLException {
    requireIngested(c, scopes, caller, "source", s.table());
    refuseRunProvenance(c, "source", s.table(), s.map().keySet());
    Function<String, RuntimeException> missing = dbMessage -> new MissingSourceColumnException(s.table(), dbMessage);
    requireRegistered(c, caller, s.table(), s.map().keySet(), missing);
    probe(c, preflightSql(s), missing);
  }

  /** #2439: a span's readings, as a lookup's table: ingested within the Entity's scopes, registered, its columns there. */
  private void preflight(Connection c, List<String> scopes, Caller caller, String name, EntityManifest.Span s)
      throws SQLException {
    Set<String> columns = s.columnsRead();
    requireIngested(c, scopes, caller, "readings", s.readings());
    refuseRunProvenance(c, "readings", s.readings(), columns);
    Function<String, RuntimeException> missing = dbMessage -> new MissingLookupColumnException(s.readings(), dbMessage,
        "spans." + name + ".on, .at and .when");
    requireRegistered(c, caller, s.readings(), columns, missing);
    probe(c, preflightSql(s.readings(), columns), missing);
  }

  private void preflight(Connection c, List<String> scopes, Caller caller, EntityManifest.Join j) throws SQLException {
    requireIngested(c, scopes, caller, "lookup", j.table());
    refuseRunProvenance(c, "lookup", j.table(), j.columnsRead());
    Function<String, RuntimeException> missing = dbMessage -> new MissingLookupColumnException(j.table(), dbMessage);
    requireRegistered(c, caller, j.table(), j.columnsRead(), missing);
    probe(c, preflightSql(j), missing);
  }

  /**
   * #2023: a {@code t_*} table is one for every tenant ingesting under its name, and so are its columns. An Entity a
   * tenant applies reads only what that tenant's own writers recorded, deny by default: a table it records none of is
   * answered as one not made yet, a column it did not record (the writers' own columns aside) as one that does
   * not exist — in PostgreSQL's own words, so the refusal tells nothing of another tenant. The hub's own tenant and the
   * operator's rebuild read the table whole: what they apply is shared. Another Entity's view is judged by its owner
   * instead (#2050).
   */
  /** The columns {@link DynamicTableWriter} adds to its {@code t_*} tables beside the source's: no tenant registers them. */
  private static final Set<String> TABLE_WRITER_COLUMNS = Stream.concat(DynamicTableWriter.SYSTEM_COLUMNS.stream(),
      Stream.concat(Stream.of(DynamicTableWriter.SEEN_RUN), FileOrder.COLUMNS.stream())).collect(Collectors.toUnmodifiableSet());

  /**
   * #2164: a REST table's run column is the hub's write provenance, never a column an entity view carries. Asked of
   * every caller, the hub's own included (it skips {@link #requireRegistered}), and of the table's kind: a {@code t_*}
   * table may hold a genuine source column of that name.
   */
  private static void refuseRunProvenance(Connection c, String role, String table, Collection<String> columns) {
    if (columns.contains(HybridJsonbSpec.RUN_COLUMN) && DynamicTableRegistry.ownsHybridTable(c, SCHEMA, table)) {
      throw new RunProvenanceMappedException(role, table);
    }
  }

  private static void requireRegistered(Connection c, Caller caller, String table, Collection<String> columns,
                                        Function<String, RuntimeException> missingColumn) {
    if (caller.tenant() == null || ManifestOwner.fromTheHub(caller.tenant())) return;
    if (entityNameFromView(SCHEMA + "." + table) != null) return;
    DynamicTableRegistry.Columns registered = DynamicTableRegistry.columns(c, caller.tenant(), SCHEMA, table);
    // The writer's own columns of THIS table's kind only: a name one writer reserves may be a source column elsewhere.
    Set<String> writersOwn = DynamicTableRegistry.ownsHybridTable(c, SCHEMA, table)
        ? HybridJsonbSpec.RESERVED_COLUMNS : TABLE_WRITER_COLUMNS;
    if (!registered.tenantIngests()) {
      throw new MissingSourceTableException("relation \"" + SCHEMA + "." + table + "\" does not exist");
    }
    for (String column : columns) {
      if (!registered.mine().contains(column) && !writersOwn.contains(column)) {
        throw missingColumn.apply("column \"" + column + "\" does not exist");
      }
    }
  }


  private static void requireIngested(Connection c, EntityManifest m) {
    // the operator's rebuild: no caller to hide anything from
    for (EntityManifest.Source s : m.sources()) requireIngested(c, m.scopes(), Caller.OPERATOR, "source", s.table());
    for (EntityManifest.Join j : m.joins()) requireIngested(c, m.scopes(), Caller.OPERATOR, "lookup", j.table());
  }

  /**
   * #2003: a table a connector writes — a {@code t_*} one (DynamicTableWriter's) or a REST target the hub recorded
   * under {@code connector} — or another Entity's view ({@code v_*}, built from such tables); never one of the hub's
   * own, which a view would hand to every reader of the Entity. A name nothing holds yet passes: it exposes nothing,
   * and the probe after this answers it as a table its connector has not made yet (409). A bound caller is judged on
   * the table's writers first ({@link #requireWritersCarry}): a name none of the tenant's connectors writes, made or
   * not, a hub table included, is the uniform 403.
   */
  private static void requireIngested(Connection c, List<String> scopes, Caller caller, String role, String table) {
    String entity = entityNameFromView(SCHEMA + "." + table);
    if (entity != null) {
      requireWithinScopes(c, scopes, caller, role, table, entity.toLowerCase(Locale.ROOT));
      return;
    }
    // Before the existence check: a bound caller learns no more of a table they may not read than of one that is not.
    if (caller.grants() != null) requireWritersCarry(c, caller.tenant(), scopes, role, table);
    if (DynamicTableRegistry.isHubDynamicTable(SCHEMA, table)) return;   // a connector's: the probe answers the rest
    boolean exists = Jdbc.exists(c, "EntityViewCompiler.requireIngested", "SELECT 1 WHERE to_regclass(?) IS NOT NULL",
        ps -> ps.setString(1, SCHEMA + "." + quoteIdent(table)));
    if (!exists) return;   // the probe answers it: a table its connector has not made yet (409)
    if (!DynamicTableRegistry.ownsHybridTable(c, SCHEMA, table)) throw new SourceNotIngestedException(role, table);
  }

  /**
   * #2048: a bound caller publishes a table only within its writers' scopes — {@link #requireWithinScopes}' rule for a
   * table: every connector of the tenant writing it carries every scope the Entity declares, and one does. Entity reads
   * ask {@code allowsAny}, so a declared scope a writer lacks would show that writer's rows to its holders. A tenant-wide
   * caller is not asked: publishing a scoped connector's table under the scopes they choose stays their gesture.
   */
  private static void requireWritersCarry(Connection c, Long tenant, List<String> scopes, String role, String table) {
    List<List<String>> writers = tenant == null ? List.of() : DynamicTableRegistry.writerTags(c, tenant, SCHEMA, table);
    if (writers.isEmpty() || !writers.stream().allMatch(tags -> tags.containsAll(scopes))) {
      throw new SourceNotReadableException(role, table);
    }
  }

  /**
   * Who asks for a compile: their grants ({@code null} = tenant-wide) and tenant (null without a tenant context), read
   * only for a bound caller. {@link #OPERATOR} is the hub's own rebuild ({@link #reshape}), which publishes nothing new
   * and hides nothing.
   */
  private record Caller(Set<String> grants, Long tenant) {
    static final Caller OPERATOR = new Caller(null, null);

    /** Whether a refusal may name the Entity {@code entity} of {@code scopes}: shared or its tenant's, in a scope it holds. */
    boolean sees(Connection c, String entity, List<String> scopes) {
      return !anotherTenants(c, entity) && (grants == null || !Collections.disjoint(grants, scopes));
    }

    /** Whether it is the Entity of a tenant that reads a shared one: its name is that tenant's. */
    boolean anotherTenants(Connection c, String entity) {
      Long owner = tenant == null ? null : owner(c, entity);
      return owner != null && !owner.equals(ManifestOwner.of(tenant));
    }
  }

  /**
   * #2042: an Entity over another Entity's view reaches no reader that one does not. Reads ask {@code allowsAny}, so
   * this Entity's scopes must be among the other's: a scopeless one is read by tenant-wide callers only, who read the
   * other already. Its scopes are read under its definition lock, shared ({@link #lockDefinitions}): a re-apply
   * narrowing them waits for this one's commit, then cannot drop the view this one reads.
   *
   * <p>A caller who may not read the other Entity ({@code callerScopes} meets none of its scopes; null = tenant-wide),
   * or whose tenant does not read it (#2050), is answered as if it were not applied: the refusal never tells them it
   * exists, nor its scopes.
   */
  private static void requireWithinScopes(Connection c, List<String> scopes, Caller caller, String role,
                                          String table, String entity) {
    EntityDefinitionLock.shared(c, entity);
    List<String> held = Jdbc.queryOne(c, "EntityViewCompiler.requireWithinScopes",
            "SELECT scopes FROM connector.entity_manifest WHERE name = ? "
                + "AND (?::bigint IS NULL OR " + ManifestOwner.READS + ")",
            ps -> {
              ps.setString(1, entity);
              ps.setObject(2, caller.tenant(), Types.BIGINT);
              ps.setObject(3, caller.tenant(), Types.BIGINT);
            },
            rs -> EntityRegistry.scopes(rs.getArray(1)))
        .orElseThrow(() -> new SourceEntityNotAppliedException(role, table, entity));
    if (held.containsAll(scopes)) return;
    Set<String> callerScopes = caller.grants();
    if (callerScopes != null && held.stream().noneMatch(callerScopes::contains)) {
      throw new SourceEntityNotAppliedException(role, table, entity);
    }
    throw new SourceEntityScopesException(role, table, entity, held, scopes);
  }

  private void probe(Connection c, String sql, Function<String, RuntimeException> missingColumn) throws SQLException {
    try (Statement st = c.createStatement()) {
      st.execute(sql);
    } catch (SQLException e) {
      if ("42P01".equals(e.getSQLState())) throw new MissingSourceTableException(firstLine(e.getMessage()));
      if ("42703".equals(e.getSQLState())) throw missingColumn.apply(firstLine(e.getMessage()));
      throw e;
    }
  }

  /**
   * #1185: the manifest's tables (sources and lookups) that keep their row history — those
   * {@code DynamicTableWriter} creates, insert-only, every version of a source row stored under the
   * {@code _run_id} that brought it and ordered by {@code id}. A table without both columns (a hybrid
   * REST target upserts by {@code external_id}; a table made by hand) holds one version per row and is
   * read whole. Asked of the catalog, not {@code information_schema}, which hides what the role cannot read.
   */
  private static Set<String> historyTables(Connection c, EntityManifest m) {
    return new HashSet<>(Jdbc.query(c, "EntityViewCompiler.historyTables",
        "SELECT r.relname FROM pg_catalog.pg_class r JOIN pg_catalog.pg_attribute a ON a.attrelid = r.oid"
            + " WHERE r.relnamespace = " + quoteLiteral(SCHEMA) + "::regnamespace AND r.relname = ANY(?)"
            + " AND a.attname IN ('id', '_run_id') AND NOT a.attisdropped GROUP BY r.relname HAVING count(*) = 2",
        ps -> ps.setArray(1, c.createArrayOf("text", tables(m))),
        rs -> rs.getString(1)));
  }

  /** The tables an entity reads: its sources, then its lookups, by name in the connector schema. */
  public static String[] tables(EntityManifest m) {
    return Stream.of(m.sources().stream().map(EntityManifest.Source::table),
        m.joins().stream().map(EntityManifest.Join::table),
        m.spans().values().stream().map(EntityManifest.Span::readings)).flatMap(t -> t).toArray(String[]::new);
  }

  /**
   * What the catalog says of the manifest's tables when the view is compiled: which keep their row
   * history (#1185), and which columns hold a date or a timestamp (#1325) or a number (#1338),
   * table → column → type name; and, among the first, which say the file of each row (#2856).
   */
  public record Sources(Set<String> history, Map<String, Map<String, String>> types,
      Map<String, MetricJoinSql.JoinedMetric> metrics, Vocabulary vocabulary, Set<String> files) {

    /**
     * No metric joined (#2288), the catalogue's units only: a reader that is no compile (#2540: the owner's come to the
     * readers with steps 3–4 of #2526).
     */
    public Sources(Set<String> history, Map<String, Map<String, String>> types) {
      this(history, types, Map.of(), Vocabulary.CATALOGUE, Set.of());
    }

    /** No column typed: every canonical column fused as text, the shape before #1325. */
    public static Sources of(Set<String> history) {
      return new Sources(history, Map.of());
    }

    /** These, read in {@code vocabulary}: a reader's, once it holds its Entity's owner's units (#2540). */
    public Sources withVocabulary(Vocabulary vocabulary) {
      return new Sources(history, types, metrics, vocabulary, files);
    }

    public String typeOf(String table, String column) {
      return types.getOrDefault(table, Map.of()).get(column);
    }

    /** The joined metrics' manifests, by name (#2304): what says the role of each column of a window. */
    public Map<String, MetricManifest> manifests() {
      Map<String, MetricManifest> manifests = new HashMap<>();
      metrics.forEach((name, joined) -> manifests.put(name, joined.manifest()));
      return manifests;
    }
  }

  /** The catalog's answer for {@code m}'s tables, read on {@code c}. */
  public static Sources sources(Connection c, EntityManifest m) {
    return new Sources(historyTables(c, m), typedColumns(c, m), Map.of(), Vocabulary.CATALOGUE,
        FileOrder.among(c, List.of(tables(m))));
  }

  /**
   * {@link #sources}, what a compile needs of its joined metrics (#2288), and the units of the Entity's owner (#2540):
   * asked by the two compiles only, on the admin pool — a reader on another role (Ask's probe on {@code ask}) reads
   * neither the metrics' definitions nor a tenant's units.
   */
  static Sources compileSources(Connection c, EntityManifest m, Map<String, String> previousView,
      Map<String, Map<String, String>> metricTypes) {
    Sources s = sources(c, m);
    return new Sources(s.history(), s.types(),
        m.metricJoins().isEmpty() ? Map.of() : MetricJoinSql.read(c, m, previousView, metricTypes),
        ownerUnits(c, m.name()), s.files());
  }

  /**
   * #2540: {@link #sources} on {@code c}, a reader's connection, in the units of the Entity's owner — read on the admin
   * pool, as the ask role reads no tenant's units. What Ask's disputed-rows probe compiles from: in the catalogue's alone
   * a source writing an owner's unit would fuse as none, and the next source's value pass as the one retained.
   */
  public Sources probeSources(Connection c, EntityManifest m) {
    return sources(c, m).withVocabulary(Jdbc.transaction(adminDs, "EntityViewCompiler.probeSources", admin -> {
      return ownerUnits(admin, m.name());
    }));
  }

  /** The units the Entity {@code name} reads: its owner's ({@link UnitsStore#vocabulary(Connection, Long)}), on {@code c}. */
  static Vocabulary ownerUnits(Connection c, String name) {
    return UnitsStore.vocabulary(c, owner(c, name));
  }

  /**
   * The owner of the stored Entity {@code entity}, none when it is shared; read on {@code c}, under the caller's lock or
   * transaction. Its callers read a stored Entity — a metric judged over it, its compile, a probe of it: none stored is
   * a broken caller, never a shared Entity.
   */
  public static Long owner(Connection c, String entity) {
    return Jdbc.queryOne(c, "EntityViewCompiler.owner", "SELECT owner_tenant_id FROM connector.entity_manifest "
        + "WHERE name = ?", ps -> ps.setString(1, entity.toLowerCase(Locale.ROOT)),
        rs -> Optional.ofNullable(rs.getObject(1, Long.class)))
        .orElseThrow(() -> new IllegalStateException("entity " + entity + " has no stored manifest"))
        .orElse(null);
  }

  private static Map<String, Map<String, String>> typedColumns(Connection c, EntityManifest m) {
    Map<String, Map<String, String>> typed = new HashMap<>();
    Jdbc.query(c, "EntityViewCompiler.typedColumns",
        "SELECT r.relname, a.attname, t.typname FROM pg_catalog.pg_class r"
            + " JOIN pg_catalog.pg_attribute a ON a.attrelid = r.oid JOIN pg_catalog.pg_type t ON t.oid = a.atttypid"
            + " WHERE r.relnamespace = " + quoteLiteral(SCHEMA) + "::regnamespace AND r.relname = ANY(?)"
            + " AND a.attnum > 0 AND NOT a.attisdropped AND t.typname IN ('date', 'timestamp', 'timestamptz',"
            + " 'int2', 'int4', 'int8', 'numeric', 'float4', 'float8')",
        ps -> ps.setArray(1, c.createArrayOf("text", tables(m))),
        rs -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)})
        .forEach(r -> typed.computeIfAbsent(r[0], t -> new HashMap<>()).put(r[1], r[2]));
    return typed;
  }

  /**
   * The type one source column fuses as on its own: a day, an instant, a whole number or a decimal — null for
   * text. {@link ColumnKind} says the family; only "whole" is the compiler's own distinction.
   */
  private static String fusedTypeOf(String sourceType) {
    if (sourceType == null) return null;
    ColumnKind kind = ColumnKind.ofType(sourceType);
    if (kind.temporal()) return "date".equals(sourceType) ? "date" : "timestamptz";
    if (kind.number()) return whole(sourceType) ? "bigint" : "numeric";
    return null;
  }

  private static boolean whole(String type) {
    return "int2".equals(type) || "int4".equals(type) || "int8".equals(type);
  }

  /**
   * #1325: the type a canonical column keeps once fused. The same business date lands as a
   * {@code timestamptz} from an ERP (an Oracle DATE, a naive timestamp: wall clock read in the
   * connection's zone, UTC by default), as a {@code date} from a PostgreSQL date or a CSV parsed with a
   * date-only pattern, as text from a CSV left as written. Every source a date → {@code date}; dates and timestamps mixed → {@code timestamptz}, a
   * date being its midnight in the Entity's zone ({@link #aligned}); one source anything else → null, text
   * as before: a written date is not guessed. A {@code match:} column too: the group is the aligned
   * value, and {@code _canonical_key} encodes that value's text ({@link #matchKeyExpressions}).
   *
   * <p>#1338, the same rule for numbers: every source whole → {@code bigint}; one decimal → {@code numeric},
   * read without trailing zeros ({@link #aligned}) so {@code 7} and {@code 7.0000} are one value, as a join key
   * already is (#1329). A number beside a date, or beside text, stays text.
   */
  static String fusedType(EntityManifest m, Sources sources, String canon) {
    Set<String> fused = new HashSet<>();
    for (EntityManifest.Source s : m.sources()) {
      String phys = validatedCanonToSrc(m, s).get(canon);
      if (phys == null) continue;
      String type = fusedTypeOf(sources.typeOf(s.table(), phys));
      if (type == null) return null;
      fused.add(type);
    }
    // #2480: a converted number is a decimal, whatever its source wrote (the apply refused any other)
    if (SourceUnits.converts(m, canon) && fused.stream().allMatch(EntityViewCompiler::decimal)) return "numeric";
    if (fused.size() <= 1) return fused.stream().findFirst().orElse(null);
    if (fused.equals(Set.of("date", "timestamptz"))) return "timestamptz";
    if (fused.equals(Set.of("bigint", "numeric"))) return "numeric";
    return null;   // a number beside a date
  }

  /**
   * One source's match key, column by column, as the view groups it (#1325): a reader that must agree with
   * {@code _canonical_key} — the search marks, written from each source table on its own — casts these to text
   * in UTC, as the view does. A key one source holds as a date and another as a timestamp is one value.
   */
  public static List<String> matchKeyExpressions(EntityManifest m, Sources sources, String table) {
    return matchKeyExpressions(m, sources,
        m.sources().stream().filter(x -> x.table().equals(table)).findFirst().orElseThrow());
  }

  /** The same, for one source of the manifest: a table listed twice has a key per listing. */
  public static List<String> matchKeyExpressions(EntityManifest m, Sources sources, EntityManifest.Source s) {
    Map<String, String> canonToSrc = validatedCanonToSrc(m, s);
    return m.match().stream().map(mc -> {
      String phys = canonToSrc.get(mc);
      return aligned(quoteIdent(phys), sources.typeOf(s.table(), phys), fusedType(m, sources, mc), m.sqlZone());
    }).toList();
  }

  /**
   * {@link #matchKeyExpressions} of {@code s}, each as the view's own column compares with it: text when the sources
   * type the column each their own way.
   */
  static List<String> groupedKey(EntityManifest m, Sources sources, EntityManifest.Source s) {
    List<String> expressions = matchKeyExpressions(m, sources, s);
    List<String> types = matchColumnTypes(m, sources);
    return IntStream.range(0, expressions.size()).mapToObj(i -> types.get(i).equals("text")
        ? "(" + expressions.get(i) + ")::text" : expressions.get(i)).toList();
  }

  /**
   * The type the view gives each {@code match:} column, in match order: {@code date}, {@code timestamptz}, {@code bigint},
   * {@code numeric}, or {@code text} — what a reader binding a key's text back to the column casts it to (#1833).
   */
  public static List<String> matchColumnTypes(EntityManifest m, Sources sources) {
    return m.match().stream().map(mc -> {
      String fused = fusedType(m, sources, mc);
      return fused == null ? "text" : fused;
    }).toList();
  }

  /**
   * #2399: the type the view gives a column the row holds — a fused column's ({@link #fusedType}), a looked-up one's —
   * null for text and for a column the row does not hold.
   */
  static String rowColumnType(EntityManifest m, Sources sources, String canon) {
    if (m.fusedColumns().contains(canon)) return fusedType(m, sources, canon);
    for (EntityManifest.Source s : m.sources())   // #2436: a reading before the latest, aligned as its column
      for (Map.Entry<String, String> e : s.previousColumns(m.match()).entrySet())
        if (e.getValue().equals(canon)) return fusedType(m, sources, e.getKey());
    for (EntityManifest.Join j : m.joins())
      for (Map.Entry<String, String> e : j.map().entrySet())
        if (e.getValue().equals(canon)) return lookupType(sources, j, e.getKey());
    return null;
  }

  /** A lookup column's own type: one source, nothing to align. */
  private static String lookupType(Sources sources, EntityManifest.Join j, String phys) {
    return fusedTypeOf(sources.typeOf(j.table(), phys));
  }

  /**
   * {@code column} as the {@code fused} type: text when that is null, as it is when it already has the
   * type, and otherwise a date (its midnight) or a naive timestamp read as UTC — never in the session's
   * zone, which is the hub JVM's.
   */
  private static String typed(String column, String sourceType, String fused, String zone) {
    return fused == null ? column + "::text" : aligned(column, sourceType, fused, zone);
  }

  /**
   * {@code column} equal to one of the bound values, as {@code DisputedRows} compares the view: a date or a
   * timestamp column as an instant (the database's own cast, in UTC), a number by value (#1338), any other as
   * its exact text (#1326 review).
   */
  private static String anyOf(String column, String sourceType, String fused, String zone) {
    if (fused == null) return column + "::text = ANY(?)";
    String cast = ColumnKind.ofType(fused).temporal() ? "timestamptz" : "numeric";
    return "(" + aligned(column, sourceType, fused, zone) + ")::" + cast + " = ANY(?::" + cast + "[])";
  }

  /**
   * {@code column} as the {@code fused} type, or as it is when there is none (text) or it already has it: a date
   * or a naive timestamp read as UTC; a whole number as a bigint; a decimal without its trailing zeros (#1338), so
   * every source says {@code 7} for {@code 7.0000} — the view, its key, its ledger and the search marks alike.
   */
  private static String aligned(String column, String sourceType, String fused, String zone) {
    if (fused == null) return column;
    return switch (fused) {
      case "numeric" -> "trim_scale(" + column + "::numeric)";
      case "bigint" -> "int8".equals(sourceType) ? column : column + "::bigint";   // the catalog says int8
      default -> fused.equals(sourceType) ? column
          : "(" + column + "::timestamp AT TIME ZONE " + quoteLiteral("date".equals(sourceType) ? zone : "UTC") + ")";
    };
  }

  /**
   * #1185: the relation a branch or a lookup reads for {@code table}, under {@code alias} ({@code null}:
   * the table's own name). Per {@code key}, a history table's current rows are those of the newest run
   * that brought the key — the run of its highest {@code id}: an older version is neither the value nor
   * a disagreement, while two rows ONE run brought for a key still disagree. In a drop folder's table (#2856) they are those
   * of the key's most recent file ({@link FileOrder}), whatever the order files were read in: never a column from each, and
   * two rows of one key inside that file still disagree. A source is partitioned by its
   * plain key columns, so a filter on the key still reaches the table; a lookup by the key its join compares
   * ({@link #lookupToKey}): {@code 7.0} then {@code 7} is one key, and a day-keyed join's times on one day are one
   * key (#1329). A source with {@code latestBy} (#2410) keeps, per key, its one row of the greatest {@code latestBy} —
   * the latest observation by event time — among every row it holds, whatever run brought it: in a stream, a re-run
   * brings only the lines it had not seen, and an older run's reading is no less an observation. The most recent
   * file, then the highest {@code id}, breaks a tie; partitioned by the same key, so the key's filter still reaches the table. Any other table
   * is read as it is.
   */
  private static String current(String table, List<String> key, Sources sources, String latestBy, String alias) {
    boolean files = sources.files().contains(table);
    String newest = FileOrder.lastFirst(files, "");
    String rel = SCHEMA + "." + quoteIdent(table);
    String window;
    String keep;
    if (latestBy != null) {
      window = "row_number() OVER (PARTITION BY " + String.join(", ", key) + " ORDER BY "
          + quoteIdent(latestBy) + " DESC NULLS LAST, " + newest + ") AS " + LATEST_ROW;
      keep = LATEST_ROW + " = 1";
    } else if (sources.history().contains(table)) {
      String version = files ? FileOrder.version("") : "_run_id";
      window = "first_value(" + version + ") OVER (PARTITION BY " + String.join(", ", key) + " ORDER BY " + newest + ") AS "
          + LATEST_RUN;
      keep = version + " IS NOT DISTINCT FROM " + LATEST_RUN;
    } else {
      return alias == null ? rel : rel + " " + alias;
    }
    return "(SELECT * FROM (SELECT *, " + window + " FROM " + rel + ownRows(table, sources, " WHERE ", "") + ") w WHERE " + keep + ") "
        + (alias == null ? quoteIdent(table) : alias);
  }

  /**
   * #2890: what keeps a view to one tenant whoever reads it, {@code lumnik_admin} or the owner of the database a customer
   * leaves with: {@code lead}, then the rows of the connection's tenant in {@code table}, under {@code alias} ({@code ""}:
   * none). Nothing for another Entity's view, which says it itself, nor for a table that names no tenant.
   */
  static String ownRows(String table, Sources sources, String lead, String alias) {
    // a view may have a tenant_id too: a column of the customer's, its own tenant's, say
    return entityNameFromView(SCHEMA + "." + table) != null || sources.typeOf(table, "tenant_id") == null ? ""
        : lead + alias + TenantRlsScope.OWN_ROWS;
  }

  /** {@link #ownRows} beside a {@link #current} that reads the table as it is; the other says it before it ranks the rows. */
  private static String ownPlainRows(String table, Sources sources, String latestBy, String alias) {
    return latestBy != null || sources.history().contains(table) ? "" : ownRows(table, sources, " AND ", alias);
  }

  /** The PG server message's first line, without the "ERROR: " prefix. */
  static String firstLine(String msg) {
    String line = msg == null ? "" : msg.lines().findFirst().orElse("");
    return line.startsWith("ERROR: ") ? line.substring(7) : line;
  }

  /** True when the 42P01 message names one of the manifest's declared source tables. */
  static boolean namesASourceTable(EntityManifest m, String dbFirstLine) {
    var matcher = Pattern.compile("relation \"([^\"]+)\"").matcher(dbFirstLine);
    if (!matcher.find()) {
      return false;
    }
    String rel = matcher.group(1);
    String bare = rel.substring(rel.lastIndexOf('.') + 1);
    return m.sources().stream().anyMatch(s -> s.table().equalsIgnoreCase(bare));
  }

  public static final String SCHEMA = "connector";
  /** What every entity view's qualified name starts with: {@link #viewName} and {@link #entityNameFromView} agree on it. */
  /** The ledger every Entity view returns beside its key columns ({@link #keyColumns}). */
  static final String CONFLICTS = "_conflicts";

  /**
   * The hub's own columns that key an Entity view's rows, as the view returns them: a {@code match:} view by
   * {@code _canonical_key}, a {@code resolution:} view by {@code _entity_id} with {@code _resolution} and {@code _handle}
   * (#850, #928). With {@link #CONFLICTS}, the only reserved columns a view returns: {@code _src}, {@code _ord} and
   * {@code _source_id} stay inside its fusion. What the view's SQL selects and what a watcher may read (#2412) alike.
   */
  static List<String> keyColumns(EntityManifest m) {
    return m.resolution() != null ? List.of("_entity_id", "_resolution", "_handle") : List.of("_canonical_key");
  }

  public static final String VIEW_PREFIX = SCHEMA + "." + HubRelations.ENTITY_VIEW;
  /** The output aliases of a lookup CTE (#846); EntityManifestParser refuses a joined column named like one. */
  static final String LOOKUP_KEY = "_k";
  static final String LOOKUP_COUNT = "_n";
  static final String LOOKUP_AMBIGUITY = "_amb";
  /** The run of a key's newest row, beside a history table's own columns (#1185); named to clash with none. */
  private static final String LATEST_RUN = quoteIdent("_lumnik_latest_run");
  /** #2410: a row's rank among its key's rows by the source's {@code latest_by}, newest first. */
  private static final String LATEST_ROW = quoteIdent("_lumnik_latest_row");

  static final String APP_ROLE = "lumnik_app";
  static final String READONLY_ROLE = "lumnik_readonly";

  /**
   * Dollar-quote tag for the guarded GRANT below, instead of a bare {@code $$}. {@code view} is
   * built from the manifest's {@code name} — normally refused by {@code EntityManifestParser}
   * unless it matches {@code [A-Za-z0-9_]+}, but this method must not rely solely on that upstream
   * gate (same "don't trust the caller" principle as {@code RlsDdl}, which this class cannot reuse
   * directly: it lives in a different package, scoped to the connector dynamic-table writers).
   */
  private static final String GRANT_TAG = "$lumnik_view$";

  /**
   * #2410: a source's {@code latest_by} orders its rows as time does: a date, a timestamp or a number, never a text — which
   * would order {@code 9:05} after {@code 10:00}. Before any DDL: the refusal leaves the stored Entity as it was.
   */
  private static void requireLatestByOrders(EntityManifest m, Sources sources) {
    // the sources' types hold their ordered columns only (typedColumns): none is a text, a boolean or anything else
    for (EntityManifest.Source s : m.sources())
      if (s.latestBy() != null && sources.typeOf(s.table(), s.latestBy()) == null)
        throw new LatestByUnorderedException(s.table(), s.latestBy());
  }

  /**
   * #2480: a source declaring a column's unit writes it as a number; #2488: so does every other source feeding that
   * column — the view holds a converted column as a decimal. A text, a date or a boolean refuses the apply.
   */
  private static void requireConvertedAreNumbers(EntityManifest m, Sources sources) {
    Map<String, EntityManifest.Source> converters = new HashMap<>();   // column → the first source converting it
    for (EntityManifest.Source s : m.sources()) for (String column : s.units().keySet()) converters.putIfAbsent(column, s);
    if (converters.isEmpty()) return;
    for (EntityManifest.Source s : m.sources())
      for (Map.Entry<String, String> mapped : validatedCanonToSrc(m, s).entrySet()) {
        String column = mapped.getKey(), phys = mapped.getValue();
        EntityManifest.Source converter = converters.get(column);
        if (converter == null || decimal(fusedTypeOf(sources.typeOf(s.table(), phys)))) continue;
        // its own declaration first: the source to repair is the one that says it converts
        throw s.units().containsKey(column) ? UnitNotANumberException.declared(s.table(), phys, column)
            : UnitNotANumberException.fed(s.table(), phys, column, converter.table());
      }
  }

  /** A fused type a converted column takes as it is: a whole number or a decimal ({@link #fusedType}, #2480). */
  private static boolean decimal(String fused) {
    return "bigint".equals(fused) || "numeric".equals(fused);
  }

  /** #1974: each point's columns, as the view just compiled types them; a text one refuses the apply. */
  private static void requirePointsAreNumbers(Connection c, EntityManifest m) {
    if (m.points().isEmpty()) return;
    Map<String, String> types = viewColumnTypes(c, m.name());
    for (int i = 0; i < m.points().size(); i++) {
      EntityManifest.Point p = m.points().get(i);
      requireNumber("points[" + i + "].lat", p.lat(), types);
      requireNumber("points[" + i + "].lon", p.lon(), types);
    }
  }

  private static void requireNumber(String at, String column, Map<String, String> types) {
    if (!isNumber(types.get(column))) throw new PointNotANumberException(at, column, types.getOrDefault(column, "absent"));
  }

  /** #1974: whether a column of this catalog type can hold a point's coordinate — at apply, and when the card is built. */
  public static boolean isNumber(String type) {
    return type != null && ColumnKind.ofType(type).number();
  }

  public static String viewName(String entityName) {
    return SCHEMA + "." + quoteIdent("v_" + entityName.toLowerCase(Locale.ROOT));
  }

  /**
   * The view's columns whose sources agreed on a date or a timestamp (#1325) or a number (#1338), with their kind —
   * what a reader compares and orders by value rather than as text.
   */
  public static Map<String, ColumnKind> viewColumnKinds(Connection c, String entityName) {
    return columnKindsOf(c, viewName(entityName));
  }

  /** {@link #viewColumnKinds} of any relation, {@code qualifiedRelation} written as SQL names it (#2242: a metric's view). */
  public static Map<String, ColumnKind> columnKindsOf(Connection c, String qualifiedRelation) {
    Map<String, ColumnKind> typed = new HashMap<>();
    columnTypesOf(c, qualifiedRelation).forEach((column, type) -> {
      ColumnKind kind = ColumnKind.ofType(type);
      if (kind.temporal() || kind.number()) typed.put(column, kind);
    });
    return typed;
  }

  /**
   * The compiled view's column types as the catalog names them — {@code text}, {@code date},
   * {@code timestamp with time zone} (#1325) — empty when the view is not compiled. What the card
   * tells Ask and views, and what an entity read filters by.
   */
  public static Map<String, String> viewColumnTypes(Connection c, String entityName) {
    return columnTypesOf(c, viewName(entityName));
  }

  /** The column types of any relation, {@code qualifiedRelation} written as SQL names it; empty when there is none. */
  public static Map<String, String> columnTypesOf(Connection c, String qualifiedRelation) {
    Map<String, String> types = new HashMap<>();
    Jdbc.query(c, "EntityViewCompiler.viewColumnTypes", "SELECT a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod)"
        + " FROM pg_catalog.pg_attribute a WHERE a.attrelid = pg_catalog.to_regclass(?) AND a.attnum > 0"
        + " AND NOT a.attisdropped",
        ps -> ps.setString(1, qualifiedRelation),
        rs -> new String[] {rs.getString(1), rs.getString(2)})
        .forEach(r -> types.put(r[0], r[1]));
    return types;
  }

  /**
   * The entity name a {@code connector.v_<name>} view was compiled from — the inverse of
   * {@link #viewName}. Returns {@code null} for anything not shaped like one of our entity views
   * (a foreign view, in any schema), so the caller can tell an entity view from a stranger's.
   */
  public static String entityNameFromView(String qualifiedView) {
    return qualifiedView != null && qualifiedView.startsWith(VIEW_PREFIX) ? qualifiedView.substring(VIEW_PREFIX.length()) : null;
  }

  /**
   * Pure: manifest -&gt; ordered [DROP, CREATE security_invoker (form B fusion), GRANT].
   *
   * <p>In three movements: the guards, the unified CTE (one UNION ALL branch per source), and the
   * outer SELECT that folds the branches into one row plus the {@code _conflicts} ledger.
   * {@code resolution:} absent groups by the declared {@code match:} columns, byte for byte as
   * today (#618 v1 compatibility); {@code resolution:} present groups by the canonical id each
   * source branch resolves to via {@link #appendResolvedSourceBranch} (design doc §8).
   */
  List<String> buildStatements(EntityManifest m, Set<String> history) {
    return buildStatements(m, Sources.of(history));
  }

  List<String> buildStatements(EntityManifest m, Sources sources) {
    requireCompilable(m);   // first: what a malformed manifest fails on, before its name makes a view's
    String view = viewName(m.name());
    String create = "CREATE VIEW " + view + " WITH (security_invoker = true) AS " + viewBody(m, sources);
    List<String> statements = new ArrayList<>(List.of("DROP VIEW IF EXISTS " + view, create));
    statements.addAll(grantStatements(view, GRANT_TAG));
    return List.copyOf(statements);
  }

  /** What the view of {@code m}, checked compilable, selects, read in {@code sources}. */
  private String viewBody(EntityManifest m, Sources sources) {
    List<String> canon = m.fusedColumns();
    boolean resolved = m.resolution() != null;

    // cte MUST build first: it is what fails fast on a malformed match/identity element (e.g. a
    // null match column), and outerSelect's own quoteIdent(null) would otherwise NPE first.
    Map<String, Fusion> fusions = new HashMap<>();
    for (String c : canon) fusions.put(c, fusion(m, sources, c));
    String cte = resolved ? unifiedCteResolved(m, canon, sources) : unifiedCte(m, canon, sources);
    String outer = resolved
        ? outerSelectResolved(m, canon, fusions)
        : outerSelect(m, canon, new LinkedHashSet<>(m.match()), m.match(), fusions);

    String fused = "WITH unified AS (\n" + cte + "\n) " + outer;
    String body = m.joins().isEmpty() ? fused : joinedBody(m, fused, sources);
    if (!m.metricJoins().isEmpty()) body = MetricJoinSql.wrap(m, body, sources);
    if (EntityPreviousSql.any(m)) body = EntityPreviousSql.wrap(m, body, sources);
    if (!m.formulas().isEmpty() || !m.durations().isEmpty()) body = EntityFormulaSql.wrap(m, body, sources);
    if (!m.spans().isEmpty()) body = EntitySpanSql.wrap(m, body, sources);
    return body;
  }

  /**
   * #2545 review: the views of {@code owner}'s Entities that read a unit per row, compiled again on {@code c} in the
   * owner's units as {@code c} reads them — a kind: Units naming a new unit, in its apply's transaction. Only their
   * per-row CASE moves, which lists the owner's names: the same columns of the same types, so each view is replaced in
   * place, and every view and metric built on it, and its grants, stay. Taken in the hub's one lock order (#2545
   * review): the metric-join graph — a metric's apply holds it with its view's DDL lock, then waits for the Entity it
   * is over — then every definition the views read, in name order, as an apply and {@link #reshape} take them. The
   * manifests are read again once locked, and the locked ones compiled: one deleted meanwhile is gone, never rebuilt.
   * None became per-row meanwhile: an Entity's apply waits for the Units apply's turn ({@link UnitsStore#readTurn}).
   * Returns the Entities replaced, in name order.
   */
  public List<String> recompilePerRowUnits(Connection c, Long owner) {
    List<EntityManifest> perRow = Jdbc.query(c, "EntityViewCompiler.ownedEntities", "SELECT yaml_text FROM "
        + "connector.entity_manifest WHERE " + ManifestOwner.OWNED_BY + " ORDER BY name",
        ps -> ManifestOwner.bind(ps, 1, owner), rs -> readable(rs.getString(1))).stream()
        .filter(m -> m != null && !SourceUnits.perRow(m).isEmpty()).toList();
    if (perRow.isEmpty()) return List.of();
    perRow.forEach(EntityViewCompiler::requireCompilable);
    MetricJoiners.lockGraph(c);
    TreeMap<String, Boolean> locks = new TreeMap<>();
    for (EntityManifest m : perRow) definitionLocks(m).forEach((name, exclusive) -> locks.merge(name, exclusive, Boolean::logicalOr));
    takeDefinitions(c, locks);
    Map<String, String> locked = storedYaml(c, perRow.stream().map(EntityManifest::name).toList());
    // but one deleted, or no longer per-row, meanwhile
    List<EntityManifest> again = perRow.stream().map(m -> readable(locked.get(m.name().toLowerCase(Locale.ROOT))))
        .filter(m -> m != null && !SourceUnits.perRow(m).isEmpty()).toList();
    List<String> replaced = again.stream().map(EntityManifest::name).toList();
    if (!replaced.isEmpty()) readAgain(c, owner, movedWith(c, owner, replaced), "the tenant named a unit", "units-apply");
    for (EntityManifest m : again)
      Jdbc.update(c, "EntityViewCompiler.replace per-row view", "CREATE OR REPLACE VIEW " + viewName(m.name())
          + " WITH (security_invoker = true) AS " + viewBody(m, compileSources(c, m, Map.of(), Map.of())), ps -> {});
    return replaced;
  }

  /**
   * The form {@link #viewBody} compiles, stored beside each manifest (V158) and raised when a rule of the view changes for
   * the Entities already stored: {@link StoredViewUpgrade} compiles the earlier ones again. Whoever raises it says in
   * {@link #recompileEarlierForm} which tenants' rows its rule moves. 2: a key of spaces is none (#2789). 3: the view
   * keeps to the connection's tenant itself (#2890), which moves no row of a reader under row-level security.
   */
  static final int VIEW_FORM = 3;

  /**
   * The upgrade replaced the view, and has not finished: {@link #recompileEarlierForm}'s second step is left. Of this form:
   * form 2 wrote 0 there, over a view that does not say its tenant.
   */
  private static final int VIEW_REPLACED = -VIEW_FORM;

  /**
   * A stored Entity whose view is not known to be of this hub's form: of an earlier one, or written since by a hub that
   * names no form ({@code view_form_at}), one still serving while this one started.
   */
  private static final String EARLIER = "(view_form < " + VIEW_FORM + " OR view_form_at IS DISTINCT FROM updated_at)";

  /** The stored Entities, by name, whose view was compiled in an earlier form. */
  List<String> ofAnEarlierForm() {
    return Jdbc.query(adminDs, "EntityViewCompiler.ofAnEarlierForm", "SELECT name FROM connector.entity_manifest "
        + "WHERE " + EARLIER + " ORDER BY name", ps -> {}, rs -> rs.getString(1));
  }

  /** How long the upgrade waits for a lock, short: a view waiting to be replaced holds its readers, and the next turn tries again. */
  private volatile String upgradeLockWait = "2s";
  /** Test seam: runs once the upgrade has looked for blank keys, no lock held. */
  private volatile Runnable afterUpgradeScan = () -> {};

  void upgradeLockWait(String wait) {
    upgradeLockWait = wait;
  }

  void afterUpgradeScan(Runnable hook) {
    afterUpgradeScan = hook;
  }

  /**
   * #2789: {@code name}'s view compiled again in this hub's form, in place: the same columns, so every view and metric
   * built on it stays. A tenant whose rows it moves is told, and what is built on the view for it ({@link #readAgain}). In
   * two steps, as a row with a blank key may land while the first waits for its locks: the view replaced, then the tenants
   * looked for again and the form written. What the old view read was committed before the second looks, so no figure of it
   * is left untold; one stopped in between goes on from there. False when an apply, or another node, did it meanwhile.
   */
  boolean recompileEarlierForm(String name) {
    Optional<EarlierForm> before = Jdbc.transaction(adminDs, "EntityViewCompiler.earlierForm", c -> {
      return earlierForm(c, name, "");
    });
    if (before.isEmpty()) return false;
    EarlierForm e = before.get();
    EntityManifest m = parser.parse(e.yaml());
    Set<Long> told = new TreeSet<>();
    if (e.keyed() && sameRules(m)) {   // #2890: only its tenant to say, and no row moves: nobody is told
      afterUpgradeScan.run();
      return underItsLocks(e, m, Set.of(), c -> {
        replacedAgain(c, e, m, true);
        writeForm(c, name, VIEW_FORM);
      });
    }
    if (!e.replaced()) {
      // the sources are read before any lock is held: a big table would keep the view's readers waiting
      told.addAll(tenantsMoved(m, e.owner(), true));
      afterUpgradeScan.run();
      if (!underItsLocks(e, m, told, c -> {
        replacedAgain(c, e, m, false);
        writeForm(c, name, VIEW_REPLACED);
      })) return false;
    }
    Set<Long> since = tenantsMoved(m, e.owner(), false);
    since.removeAll(told);
    return underItsLocks(new EarlierForm(name, e.yaml(), e.owner(), true, false), m, since, c -> {
      if (m.resolution() != null) forgetBlankIdentities(c, e.owner(), name);
      writeForm(c, name, VIEW_FORM);
    });
  }

  /** The view of {@code e} in this hub's form; {@code sameFigures}: the metrics that read it keep their definition (#2890). */
  private void replacedAgain(Connection c, EarlierForm e, EntityManifest m, boolean sameFigures) throws SQLException {
    if (!compiledAgainInPlace(c, m)) throw new IllegalStateException("its view has other columns");
    if (sameFigures) metrics.restateOver(c, movedWith(c, e.owner(), List.of(e.name())).keySet());
  }

  /** Whether the stored view of {@code m} differs from this hub's by the rules {@link #withoutTheRules} knows at most. */
  private boolean sameRules(EntityManifest m) {
    return Jdbc.transaction(adminDs, "EntityViewCompiler.sameRules", c -> {
      return sameRules(c, m, existingTypes(c, m));
    });
  }

  private boolean sameRules(Connection c, EntityManifest m, Map<String, String> types) {
    return withoutTheRules(definitionOf(c, m.name())).equals(withoutTheRules(definitionNow(c, m, compileSources(c, m, types, Map.of()))));
  }

  private static Map<String, String> existingTypes(Connection c, EntityManifest m) {
    Map<String, String> types = columnTypesOf(c, viewName(m.name()));
    if (types.isEmpty()) throw new IllegalStateException("it has no view");
    return types;
  }

  /**
   * A stored Entity whose view is of an earlier form: its name, its definition, its owner, null for a shared one, and
   * whether its view is this hub's already ({@link #VIEW_REPLACED}), and whether a key of spaces is none there already
   * (form 2).
   */
  private record EarlierForm(String name, String yaml, Long owner, boolean replaced, boolean keyed) {}

  private static Optional<EarlierForm> earlierForm(Connection c, String name, String lock) {
    return Jdbc.queryOne(c, "EntityViewCompiler.earlierForm", "SELECT yaml_text, owner_tenant_id, view_form = "
        + VIEW_REPLACED + " AND view_form_at IS NOT DISTINCT FROM updated_at, view_form >= 2 AND view_form_at IS NOT DISTINCT FROM "
        + "updated_at FROM connector.entity_manifest WHERE name = ? AND "
        + EARLIER + lock, ps -> ps.setString(1, name),
        rs -> new EarlierForm(name, rs.getString(1), rs.getObject(2, Long.class), rs.getBoolean(3), rs.getBoolean(4)));
  }

  private static void writeForm(Connection c, String name, int form) {
    Jdbc.update(c, "EntityViewCompiler.viewForm", "UPDATE connector.entity_manifest SET view_form = ?, view_form_at = "
        + "updated_at WHERE name = ?", ps -> {
          ps.setInt(1, form);
          ps.setString(2, name);
        });
  }

  /**
   * {@code tenants} told, then {@code step}, in one transaction under the locks of an apply, the Entity's row before any
   * watch as every writer takes them; false when {@code e} moved.
   */
  private boolean underItsLocks(EarlierForm e, EntityManifest m, Set<Long> tenants, ConnectionWork step) {
    return Jdbc.transaction(adminDs, "EntityViewCompiler.recompileEarlierForm", c -> {
      Jdbc.update(c, "EntityViewCompiler.upgradeLockWait", "SET LOCAL lock_timeout = '" + upgradeLockWait + "'", ps -> {});
      MetricJoiners.lockGraph(c);
      lockDefinitions(c, m);
      // applied, deleted or compiled again meanwhile
      if (!earlierForm(c, e.name(), " FOR UPDATE").equals(Optional.of(e))) return false;
      Map<String, Long> moved = tenants.isEmpty() ? Map.of() : movedWith(c, e.owner(), List.of(e.name()));
      for (long tenant : tenants) readAgain(c, tenant, moved, "the Entity's view changed with the hub", "view-upgrade");
      step.run(c);
      return true;
    });
  }

  /**
   * The tenants whose rows the view compiled again moves: those with a blank key; every tenant, {@code asStored}, when the
   * stored view differs by more than the key's rule — it is of any earlier hub, and a unit's name learnt since, say, is
   * written in it.
   */
  private Set<Long> tenantsMoved(EntityManifest m, Long owner, boolean asStored) {
    return Jdbc.transaction(adminDs, "EntityViewCompiler.tenantsMoved", c -> {
      Map<String, String> types = existingTypes(c, m);
      if (asStored && !sameRules(c, m, types)) return new TreeSet<>(refreshes.universe(c, owner));
      return tenantsWithABlankKey(c, m, owner);
    });
  }

  /** What the database would say of {@code m}'s view compiled now, as {@link #definitionOf} says of the stored one: a view of the session's own, dropped. */
  private String definitionNow(Connection c, EntityManifest m, Sources sources) {
    String probe = "pg_temp." + quoteIdent("_lumnik_view_now");
    Jdbc.update(c, "EntityViewCompiler.definitionNow", "CREATE TEMP VIEW " + quoteIdent("_lumnik_view_now") + " AS "
        + viewBody(m, sources), ps -> {});
    String now = Jdbc.queryOne(c, "EntityViewCompiler.definitionNow", "SELECT pg_get_viewdef(?::regclass)",
        ps -> ps.setString(1, probe), rs -> rs.getString(1)).orElseThrow();
    Jdbc.update(c, "EntityViewCompiler.definitionNow drop", "DROP VIEW " + probe, ps -> {});
    return now;
  }

  /**
   * A view's definition without what {@link #keyed(String)} and {@link #ownRows} add, as the database prints it; its
   * parentheses fall with it.
   */
  private static String withoutTheRules(String definition) {
    return definition.replaceAll("[()]", "").replaceAll("\\s+", " ").replaceAll(" AND btrim\\S+ <> ''::text", "")
        .replaceAll(" (AND|WHERE) \\S*tenant_id = NULLIFcurrent_setting'app\\.current_tenant'::text, true, ''::text::bigint", "");
  }

  /**
   * V158's own rule, for what a hub from before wrote since: no person is asked about an identity of spaces. Of
   * {@code owner}'s Entity, in its tenant; of a shared one (null), in each.
   */
  private static void forgetBlankIdentities(Connection c, Long owner, String entity) {
    Jdbc.update(c, "EntityViewCompiler.forgetBlankIdentities", "DELETE FROM core.entity_identity i WHERE i.entity_type = ? "
        + "AND (?::bigint IS NULL OR i.tenant_id = ?::bigint) AND btrim(i.source_id) = '' AND NOT EXISTS (SELECT 1 FROM core.entity_assertion a WHERE a.left_identity_ref = "
        + "i.identity_ref OR a.right_identity_ref = i.identity_ref)", ps -> {
          ps.setString(1, entity);
          ps.setObject(2, owner);
          ps.setObject(3, owner);
        });
  }

  /** The tenants reading {@code m} that hold a row whose key is there and blank in one of its sources. */
  private Set<Long> tenantsWithABlankKey(Connection c, EntityManifest m, Long owner) {
    Set<Long> tenants = new TreeSet<>();
    for (EntityManifest.Source s : m.sources())
      tenants.addAll(tenantsWithABlank(c, m, s, m.resolution() == null ? matchKey(s, validatedCanonToSrc(m, s), m.match())
          : List.of(m.resolution().physicalIdentityColumn(s)), owner));
    if (owner != null) tenants.retainAll(Set.of(owner));   // a table is shared by name, an Entity read by its owner
    return tenants;
  }

  /**
   * The tenants that hold a blank value in one of {@code columns} of {@code m}'s source {@code s}. Another Entity's view
   * does not say whose its rows are: a value of its row comes from a row of its sources, where it is looked for, more
   * tenants than need be at worst. Its own key is never blank once that Entity is compiled again, which told the views over
   * it; of a column it computes or looks up, nothing is known: every tenant.
   */
  private Set<Long> tenantsWithABlank(Connection c, EntityManifest m, EntityManifest.Source s, List<String> columns, Long owner) {
    Sources sources = sources(c, m);
    List<String> texts = columns.stream().filter(k -> sources.typeOf(s.table(), k) == null).toList();
    if (texts.isEmpty()) return Set.of();
    String inner = entityNameFromView(SCHEMA + "." + s.table());
    if (inner == null)
      return new TreeSet<>(Jdbc.query(c, "EntityViewCompiler.tenantsWithABlank", "SELECT DISTINCT tenant_id FROM " + SCHEMA
          + "." + quoteIdent(s.table()) + " WHERE " + texts.stream().map(k -> "(" + quoteIdent(k) + " IS NOT NULL AND "
              + missingKey(s, sources, k, true) + ")").collect(Collectors.joining(" OR ")), ps -> {}, rs -> rs.getLong(1)));
    EntityManifest beneath = readable(storedYaml(c, List.of(inner)).values().stream().findFirst().orElse(null));
    if (beneath == null) return new TreeSet<>(refreshes.universe(c, owner));
    Set<Long> tenants = new TreeSet<>();
    boolean keyed = beneath.resolution() == null && earlierForm(c, inner.toLowerCase(Locale.ROOT), "")
        .filter(f -> !f.keyed()).isEmpty();
    for (String column : texts) {
      if (keyed && beneath.match().contains(column)) continue;
      if (!beneath.fusedColumns().contains(column)) return new TreeSet<>(refreshes.universe(c, owner));
      for (EntityManifest.Source under : beneath.sources()) {
        String physical = sourceColumn(beneath, under, column);
        if (physical != null) tenants.addAll(tenantsWithABlank(c, beneath, under, List.of(physical), owner));
      }
    }
    return tenants;
  }

  /**
   * The Entities whose rows move with those of {@code replaced}, themselves and each that reads one at any depth, by name
   * with its owner (null: shared): {@code owner}'s, as no other reads an Entity a tenant holds; of a shared one, all.
   */
  private static Map<String, Long> movedWith(Connection c, Long owner, List<String> replaced) {
    Set<String> names = replaced.stream().map(n -> n.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
    record Held(String name, Long owner) {}
    Map<String, Long> moved = new TreeMap<>();
    Jdbc.query(c, "EntityViewCompiler.movedWith", "SELECT name, owner_tenant_id FROM connector.entity_manifest WHERE "
        + "?::bigint IS NULL OR owner_tenant_id = ?::bigint", ps -> {
          ps.setObject(1, owner);
          ps.setObject(2, owner);
        }, rs -> new Held(rs.getString(1).toLowerCase(Locale.ROOT), rs.getObject(2, Long.class))).stream()
        .filter(h -> names.contains(h.name())
            || readsOneOf(c, h.owner() == null ? DeploymentTenancy.HUBADMIN_TENANT : h.owner(), h.name(), names))
        .forEach(h -> moved.put(h.name(), h.owner()));
    return moved;
  }

  /**
   * #2719: the rows of {@code tenant}'s and the shared Entities among {@code rows} ({@link #movedWith}) read otherwise
   * with no run to say so: what follows runs is told here, in the views' own transaction. The stored results over them stop serving
   * until they are computed again, a build already on its way included; the row Processes read the rows again and
   * decide, nothing forgotten, and once more those a withdrawn result reaches when it is published; the Search indexes
   * are owed a projection. In the hub's lock order: each join's memory, the Processes' rows and watches, and last the
   * publish locks, by metric ({@link MetricRefreshStore#withdraw}). Called before the view is replaced: a sweep of a
   * Process's subjects holds its watch, then reads the view on another connection, a wait PostgreSQL does not see.
   *
   * @param cause what a Process is told
   * @param mark  the reason of a Search mark
   */
  private void readAgain(Connection c, long tenant, Map<String, Long> rows, String cause, String mark) {
    Set<String> moved = rows.entrySet().stream().filter(e -> e.getValue() == null || e.getValue() == tenant)
        .map(Map.Entry::getKey).collect(Collectors.toCollection(TreeSet::new));
    List<MetricRefreshStore.Materialised> over = refreshes.materialisedOn(c, tenant, moved);
    record Join(String entity, String metric) {}
    over.stream().flatMap(m -> MetricJoiners.of(c, m.metric(), m.owner()).stream().map(e -> new Join(e.entity(), m.metric())))
        .sorted(Comparator.comparing(Join::entity).thenComparing(Join::metric))
        .forEach(join -> MetricJoinWatch.reachAllAtNextResult(c, tenant, join.entity(), join.metric()));
    long event = ProcessClockSweep.tick(Instant.now());
    for (String entity : moved) {
      RowWatchStore.replayAllOn(c, tenant, VIEW_PREFIX + entity, cause, event);
      for (String index : searchMarks.validIndexNamesForEntity(c, tenant, entity))
        searchMarks.markAll(c, tenant, index, entity, mark);
    }
    over.forEach(m -> refreshes.withdraw(c, tenant, m.metric(), m.definitionVersion(), "apply"));
  }

  /** Whether {@code entity} reads one of {@code names}; yes when a definition on the way is not one this hub reads: its view answers still. */
  private static boolean readsOneOf(Connection c, long tenant, String entity, Set<String> names) {
    try {
      return MetricWatermark.reads(c, tenant, entity).filter(r -> !Collections.disjoint(r.entities(), names)).isPresent();
    } catch (IllegalArgumentException unreadable) {
      LOG.debugf("entity %s: what it reads is not known, its definition or one beneath is unreadable: told", entity);
      return true;
    }
  }

  /**
   * The grants of a hub view: {@code SELECT} to the app role, then to the readonly role inside a {@code DO} block
   * dollar-quoted by {@code tag}, where only the absent role (a plain %test database) is swallowed: no default
   * privilege covers a failed grant (#2008).
   */
  public static List<String> grantStatements(String view, String tag) {
    return List.of(
        "GRANT SELECT ON " + view + " TO " + APP_ROLE,
        "DO " + tag + " BEGIN GRANT SELECT ON " + view + " TO " + READONLY_ROLE
            + "; EXCEPTION WHEN undefined_object THEN NULL; END " + tag);
  }

  /** #846: wrap the untouched fused view in one LEFT JOIN per lookup. See the design doc §5. */
  private static String joinedBody(EntityManifest m, String fusedSql, Sources sources) {
    return joinedBody(m, m.joins(), fusedSql, sources, List.of());
  }

  /** The same with {@code joins} only, {@code carried} columns of the fused rows kept beside the view's own (#2720). */
  static String joinedBody(EntityManifest m, List<EntityManifest.Join> joins, String fusedSql, Sources sources,
                           List<String> carried) {
    String n = quoteIdent(LOOKUP_COUNT);
    StringBuilder sb = new StringBuilder("WITH fused AS (").append(fusedSql).append(")");
    for (int k = 0; k < joins.size(); k++) sb.append(",\n").append(lookupCte(m, joins.get(k), k, sources));
    sb.append("\nSELECT ");
    for (String c : m.fusedColumns()) sb.append("f.").append(quoteIdent(c)).append(", ");
    for (int k = 0; k < joins.size(); k++) {
      for (String canon : joins.get(k).map().values()) {
        sb.append("CASE WHEN lk").append(k).append('.').append(n).append(" = 1 THEN lk").append(k).append('.')
          .append(quoteIdent(canon)).append(" END AS ").append(quoteIdent(canon)).append(", ");
      }
    }
    // The technical columns of the fused body travel through unchanged (keyColumns), then the ledger
    sb.append(keyColumns(m).stream().map(c -> "f." + quoteIdent(c)).collect(Collectors.joining(", ")));
    sb.append(", f.").append(quoteIdent(CONFLICTS));
    for (int k = 0; k < joins.size(); k++) {
      sb.append(" || (CASE WHEN lk").append(k).append('.').append(n).append(" > 1 THEN lk").append(k)
        .append('.').append(quoteIdent(LOOKUP_AMBIGUITY)).append(" ELSE '{}'::jsonb END)");
    }
    sb.append(" AS ").append(quoteIdent("_conflicts"));
    if (!SourceUnits.perRow(m).isEmpty()) sb.append(", f.").append(quoteIdent(SourceUnits.UNITS));
    for (String c : carried) sb.append(", f.").append(quoteIdent(c));
    sb.append("\nFROM fused f");
    for (int k = 0; k < joins.size(); k++) {
      sb.append("\nLEFT JOIN lk").append(k).append(" ON ")
        .append(lookupFrom(m, sources, joins.get(k), "f"))
        .append(" = lk").append(k).append('.').append(quoteIdent(LOOKUP_KEY));
    }
    return sb.toString();
  }

  /**
   * One row per distinct key, with its multiplicity {@code _n}. Every aggregate shares ONE total
   * order — the tuple of all projected physical columns, ::text COLLATE "C" NULLS LAST — so element i
   * of every array is the same lookup row and the JSON bytes do not depend on physical row order.
   *
   * <p>{@code MATERIALIZED} (#871): a plain {@code WITH lk0 AS (...)} is referenced exactly once
   * ({@code joinedBody}'s own {@code LEFT JOIN}), so Postgres 12+ is free to inline it — and a filter
   * on any OTHER canonical column of {@code fused} (every one of them an aggregate the planner cannot
   * estimate the selectivity of) always costs that
   * expression a {@code rows=1} guess. When the planner picks a Nested Loop on that guess, an inlined
   * {@code lk0} is not a relation it can cache across outer rows — it is this CTE's own
   * {@code GroupAggregate} pipeline, re-run once per outer row. Measured: 10.5 s at 10,000 fused rows
   * against 208 ms for the identical read with no filter (#868's verification, #871). Forcing
   * materialization makes Postgres compute this lookup exactly once regardless of that misestimate —
   * confirmed with {@code enable_hashjoin}/{@code enable_mergejoin} off (which would otherwise hide a
   * regression behind a planner that simply avoided the Nested Loop that day): the lookup's own
   * {@code GroupAggregate} drops to {@code loops=1} and the Nested Loop's inner side becomes a
   * {@code CTE Scan}, reading the already-computed tuplestore. See
   * {@code EntityJoinLookupMaterializedIT}.
   */
  private static String lookupCte(EntityManifest m, EntityManifest.Join j, int k, Sources sources) {
    String key = lookupToKey(m, sources, j);
    String ord = j.map().keySet().stream()
        .map(phys -> quoteIdent(phys) + "::text COLLATE \"C\" NULLS LAST")
        .collect(Collectors.joining(", "));
    StringBuilder sb = new StringBuilder("lk").append(k).append(" AS MATERIALIZED (SELECT ")
        .append(key).append(" AS ").append(quoteIdent(LOOKUP_KEY))
        .append(", count(*) AS ").append(quoteIdent(LOOKUP_COUNT));
    j.map().forEach((phys, canon) -> sb.append(", (array_agg(")
        .append(typed(quoteIdent(phys), sources.typeOf(j.table(), phys), lookupType(sources, j, phys), m.sqlZone()))
        .append(" ORDER BY ").append(ord).append("))[1] AS ").append(quoteIdent(canon)));
    String ambiguity = j.map().entrySet().stream()
        .map(e -> quoteLiteral(e.getValue()) + ", jsonb_agg(jsonb_build_object('src', "
            + quoteLiteral(j.table()) + "::text, 'value', " + quoteIdent(e.getKey())
            + "::text) ORDER BY " + ord + ")")
        .collect(Collectors.joining(", "));
    return sb.append(", jsonb_build_object(").append(ambiguity).append(") AS ")
        .append(quoteIdent(LOOKUP_AMBIGUITY)).append(" FROM ")
        .append(current(j.table(), List.of(key), sources, null, null)).append(" WHERE ").append(quoteIdent(j.to()))
        .append(" IS NOT NULL").append(ownPlainRows(j.table(), sources, null, "")).append(" GROUP BY 1)").toString();
  }

  /** The fused {@code from} of row {@code alias}, compared as the lookup's key it meets ({@link #lookupToKey}). */
  static String lookupFrom(EntityManifest m, Sources sources, EntityManifest.Join j, String alias) {
    return JoinKeys.compared(alias + "." + quoteIdent(j.from()), fusedType(m, sources, j.from()),
        sources.typeOf(j.table(), j.to()), m.sqlZone());
  }

  /** A lookup's key, compared as the fused {@code from} it meets ({@link JoinKeys#compared}, #1329). */
  public static String lookupToKey(EntityManifest m, Sources sources, EntityManifest.Join j) {
    return JoinKeys.compared(quoteIdent(j.to()), sources.typeOf(j.table(), j.to()), fusedType(m, sources, j.from()),
        m.sqlZone());
  }

  /**
   * #2438: a join of another Entity's view, its key read off one of that Entity's SOURCES rather than off the view:
   * {@code expression} is that Entity's match key as its view groups it ({@link #matchKeyExpressions}), the value its
   * view's {@code to} column holds, compared as {@link #lookupToKey} compares that column.
   */
  public static String joinedToKey(EntityManifest m, Sources sources, EntityManifest.Join j, String expression) {
    return JoinKeys.compared(expression, sources.typeOf(j.table(), j.to()), fusedType(m, sources, j.from()), m.sqlZone());
  }

  /** The SQL type of a join's compared key ({@link JoinKeys#comparedType}): what a value read off it is bound as. */
  public static String lookupKeyType(EntityManifest m, Sources sources, EntityManifest.Join j) {
    return JoinKeys.comparedType(fusedType(m, sources, j.from()), sources.typeOf(j.table(), j.to()));
  }

  /**
   * One source's {@code from} key for a join, as the view compares it — the source's value aligned to the fused type,
   * then {@link JoinKeys#compared} — for a reader that scans that source table on its own (the search marks).
   * {@code qualifier} prefixes the source's physical {@code from} column as the reader aliases it ({@code ""} or
   * {@code "s."}).
   */
  public static String lookupFromKey(EntityManifest m, Sources sources, EntityManifest.Join j, String sourceTable,
                                     String physicalColumn, String qualifier) {
    String fused = fusedType(m, sources, j.from());
    return JoinKeys.compared(aligned(qualifier + quoteIdent(physicalColumn), sources.typeOf(sourceTable, physicalColumn),
        fused, m.sqlZone()), fused, sources.typeOf(j.table(), j.to()), m.sqlZone());
  }

  /** A relation shaped like the entity view for one probe, and the columns whose values bind its {@code ?}, in order. */
  public record ProbeRelation(String sql, List<String> paramColumns) {}

  /**
   * #965 — the entity view restricted to what ONE disputed-rows probe reads, for a {@code match:}
   * entity: the match columns, the {@code probed} column's representative and ledger, and the
   * representative of each other filtered column. It fuses only the records that can pass the probe
   * instead of every record of the entity: the view's {@code _conflicts} ledger cannot be pushed
   * below its {@code GROUP BY}, so reading it through the view computes it for the whole entity
   * (7x the answer at 100k records, 15 s at 1M).
   *
   * <p>A record can pass only if a source holds one of the probed values (CTE {@code h}) AND its
   * sources disagree on the probed column (CTE {@code k}: two distinct non-null values, the ledger's
   * own condition). Both are necessary conditions of the probe's predicate, so every record that could
   * pass is kept whole — all its source rows, which the aggregates need — and fused by
   * {@link Fusion#representative} and {@link Fusion#ledger}, the view's own. A filter on a {@code match:}
   * column also narrows {@code h}, as Postgres does through the view. {@code k} reads only the keys
   * {@code h} found: its cost follows the probed value's frequency, not the entity's size.
   *
   * <p>{@code sources} is the view's own ({@link #sources}): the branches read only a history
   * table's current rows, as the view does. {@code h} and {@code k} read every version, which only
   * widens a necessary condition — a record they keep in vain is fused and fails the probe.
   *
   * <p>Empty — the caller reads the view — for a {@code resolution:} entity (no match key to group
   * by), when a column involved comes from a {@code joins:} lookup (whose values the sources do not
   * hold), or when no source maps the probed column.
   */
  public Optional<ProbeRelation> probeRelation(EntityManifest m, Sources sources, String probed,
                                               List<String> filtered) {
    List<String> match = m.match();
    if (m.resolution() != null || match == null || match.isEmpty()) return Optional.empty();
    Set<String> joined = m.joins().stream().flatMap(j -> j.map().values().stream()).collect(Collectors.toSet());
    if (match.contains(probed) || joined.contains(probed) || filtered.stream().anyMatch(joined::contains)) {
      return Optional.empty();
    }
    EntityManifest.ColumnMeta meta = m.columns().get(probed);
    if (meta != null && Boolean.FALSE.equals(meta.conflicts())) return Optional.empty();   // never disputed (#1449)
    List<String> keyFilters = filtered.stream().filter(match::contains).distinct().toList();
    List<String> carried = new ArrayList<>(List.of(probed));
    filtered.stream().filter(c -> !match.contains(c) && !carried.contains(c)).forEach(carried::add);
    List<String> canon = new ArrayList<>(match);
    canon.addAll(carried);

    String keyAliases = IntStream.range(0, match.size()).mapToObj(i -> quoteIdent("_k" + i)).collect(Collectors.joining(", "));
    List<String> params = new ArrayList<>();
    List<String> holders = new ArrayList<>();
    List<String> readers = new ArrayList<>();
    List<String> branches = new ArrayList<>();
    String probedFused = fusedType(m, sources, probed);
    for (int i = 0; i < m.sources().size(); i++) {
      EntityManifest.Source s = m.sources().get(i);
      StringBuilder branch = new StringBuilder();
      appendSourceBranch(branch, m, s, i, canon, sources);   // also the guard: every match column is mapped
      Map<String, String> canonToSrc = validatedCanonToSrc(m, s);
      List<String> keyCols = matchKeyExpressions(m, sources, s.table()).stream().map(k -> k + "::text").toList();
      String tuple = "(" + String.join(", ", keyCols) + ")";
      branches.add(branch.append(" AND ").append(tuple).append(" IN (SELECT ").append(keyAliases).append(" FROM k)").toString());

      String physProbed = canonToSrc.get(probed);
      if (physProbed == null) continue;   // this source holds no value for the column: nothing for h or k
      String table = SCHEMA + "." + quoteIdent(s.table());
      // The probed value as the view fuses it (#1325): a date read as its timestamp when the column mixes them.
      String probedValue = probedFused == null ? null
          : typed(quoteIdent(physProbed), sources.typeOf(s.table(), physProbed), probedFused, m.sqlZone());
      // #2480: in the column's unit, as the view fuses it: a value a source writes in lb is compared in kg
      String probedConverted = probedValue == null ? null
          : SourceUnits.converted(sources.vocabulary(), m, s, probed, probedValue, "");
      String probedText = probedFused == null ? quoteIdent(physProbed) + "::text" : "(" + probedConverted + ")::text";
      String keySelect = IntStream.range(0, keyCols.size())
          .mapToObj(j -> keyCols.get(j) + " AS " + quoteIdent("_k" + j)).collect(Collectors.joining(", "));
      StringBuilder holder = new StringBuilder("SELECT ").append(keySelect).append(" FROM ").append(table)
          .append(" WHERE ").append(probedConverted != null && !probedConverted.equals(probedValue)
              ? "(" + probedConverted + ")::numeric = ANY(?::numeric[])"
              : anyOf(quoteIdent(physProbed), sources.typeOf(s.table(), physProbed), probedFused, m.sqlZone()));
      params.add(probed);
      for (String kf : keyFilters) {
        String physKey = canonToSrc.get(kf);
        holder.append(" AND ").append(anyOf(quoteIdent(physKey), sources.typeOf(s.table(), physKey), fusedType(m, sources, kf), m.sqlZone()));
        params.add(kf);
      }
      holders.add(holder.toString());
      readers.add("SELECT " + keySelect + ", " + probedText + " AS v FROM " + table
          + " WHERE " + tuple + " IN (SELECT " + keyAliases + " FROM h)");
    }
    if (holders.isEmpty()) return Optional.empty();

    StringBuilder sb = new StringBuilder("(WITH h AS (").append(String.join("\nUNION\n", holders)).append("),\n")
        .append("k AS (SELECT ").append(keyAliases).append(" FROM (").append(String.join("\nUNION ALL\n", readers))
        .append(") x GROUP BY ").append(keyAliases).append(" HAVING min(v) <> max(v)),\n")
        .append("unified AS (").append(String.join("\nUNION ALL\n", branches)).append(")\nSELECT ");
    String groupBy = match.stream().map(c -> quoteIdent(c)).collect(Collectors.joining(", "));
    sb.append(groupBy);
    for (String c : carried) sb.append(", ").append(fusion(m, sources, c).representative(c)).append(" AS ").append(quoteIdent(c));
    sb.append(", jsonb_strip_nulls(jsonb_build_object(").append(quoteLiteral(probed)).append(", ")
      .append(fusion(m, sources, probed).ledger(probed)).append(")) AS ").append(quoteIdent("_conflicts"))
      .append("\nFROM unified GROUP BY ").append(groupBy).append(")");
    return Optional.of(new ProbeRelation(sb.toString(), List.copyOf(params)));
  }

  /**
   * #2323: the pages of the view's match keys, read from its sources and nothing else — no lookup, no metric window, no
   * formula. {@code SELECT <keys> ... ORDER BY <keys> LIMIT ?}, the first page and the page after a key.
   *
   * <p>The view's key set is its sources' rows that carry a whole match key, grouped by it; its joins are all
   * {@code LEFT JOIN}s of one row per key, so they add and drop none. Each branch below is that source's own: the keys of
   * all its rows, current or not ({@link #keyRows}) — every key has a current row, the newest it has, so they are the
   * view's own keys, and none waits for a window over the rows after it (#2748). The key as {@link #matchKeyExpressions} writes it (the expression {@code MatchIndexes}
   * indexes, so a branch's {@code GROUP BY}/{@code ORDER BY}/{@code LIMIT} walks that index), as text when the view's
   * column is. Each also keeps only its own first {@code size} distinct keys after the one given — the page's keys are
   * among them — so a page reads a number of source rows that follows its size, not what is left of the table.
   *
   * <p>The page runs on {@code readonly}, where the sources' row-level security keeps the tenant's rows; each branch
   * names the tenant too, which leads the managed index.
   *
   * <p>Known limit: when the sources fuse a key to text across mixed types (a whole number beside text), a branch orders
   * by {@code col::text}, which the managed index on the bare column cannot serve; that branch groups and sorts its whole
   * source on every page. Measured at 20,000 whole numbers beside 10,000 texts (pages of 500): 120 to 210 ms a page, first and
   * last alike, against 8 ms when the key is typed alike. Linear in the source per page, so quadratic over a pass; not
   * fixed here.
   *
   * <p>A key of several columns is read downstream as one {@code = ANY} per column, trimmed to the exact tuples: a
   * superset only on a page that crosses from one value of a column to the next. Measured at 20,000 rows of a
   * three-by-seven-thousand key: 5 % more source rows over all 40 pages (20,999 against 20,000), the worst page twice its
   * 500; a row-wise form was not worth risking the pushdown into each source's index.
   *
   * <p>Only for a {@code match:} Entity (a {@code resolution:} one has no match key).
   */
  public static KeysPage keysPage(EntityManifest m, Sources sources) {
    return new KeysPage(keysSql(m, sources, false), keysSql(m, sources, true), m.sources().size());
  }

  private static String keysSql(EntityManifest m, Sources sources, boolean after) {
    List<String> match = m.match();
    List<String> types = matchColumnTypes(m, sources);
    List<String> casts = types.stream().map(t -> "?::" + t).toList();
    String names = IntStream.rangeClosed(1, match.size()).mapToObj(Integer::toString).collect(Collectors.joining(", "));
    String cols = match.stream().map(c -> quoteIdent(c)).collect(Collectors.joining(", "));
    List<String> branches = new ArrayList<>();
    for (EntityManifest.Source s : m.sources()) {
      List<String> exprs = matchKeyExpressions(m, sources, s);   // this source's own columns, never the first of its table
      List<String> typed = new ArrayList<>();
      for (int i = 0; i < match.size(); i++) typed.add("text".equals(types.get(i)) ? exprs.get(i) + "::text" : exprs.get(i));
      StringBuilder branch = new StringBuilder("(SELECT ");
      for (int i = 0; i < match.size(); i++) {
        branch.append(i == 0 ? "" : ", ").append(typed.get(i)).append(" AS ").append(quoteIdent(match.get(i)));
      }
      branch.append(keyRows(SCHEMA + "." + quoteIdent(s.table()), s, matchKey(s, validatedCanonToSrc(m, s), match), sources))
          .append(" AND tenant_id = ?");
      if (after) branch.append(" AND (").append(String.join(", ", typed)).append(") > (").append(String.join(", ", casts)).append(")");
      branches.add(branch.append(" GROUP BY ").append(names).append(" ORDER BY ").append(names).append(" LIMIT ?)").toString());
    }
    return "SELECT " + cols + " FROM (" + String.join("\nUNION\n", branches) + ") keys ORDER BY " + cols + " LIMIT ?";
  }

  /** {@link #keysPage}: the SQL of the first page and of a page after a key, and what binds their {@code ?}. */
  public record KeysPage(String first, String next, int sources) {

    public String sql(boolean after) {
      return after ? next : first;
    }

    /**
     * Binds a page from parameter 1: per source the tenant, the key after which the page starts (none for the first
     * page) and the page size; then the size once more.
     */
    public void bind(PreparedStatement ps, long tenant, List<String> after, int size) throws SQLException {
      int at = 1;
      for (int i = 0; i < sources; i++) {
        ps.setLong(at++, tenant);
        if (after != null) for (String value : after) ps.setString(at++, value);
        ps.setInt(at++, size);
      }
      ps.setInt(at, size);
    }
  }

  /** EntityManifestParser owns these refusals; reaching them here means it was skipped. */
  private static void requireCompilable(EntityManifest m) {
    if (Text.blank(m.name()))
      throw new IllegalStateException("manifest has a null/blank name — validate before compilation");
    boolean hasMatch = m.match() != null && !m.match().isEmpty();
    boolean hasResolution = m.resolution() != null;
    if (!hasMatch && !hasResolution)
      throw new IllegalStateException(
          "manifest '" + m.name() + "' has neither match nor resolution columns — validate before compilation");
    if (m.sources() == null || m.sources().isEmpty())
      throw new IllegalStateException("manifest '" + m.name() + "' has no sources — validate before compilation");
    if (hasResolution && (m.resolution().identity() == null || m.resolution().identity().isEmpty()))
      throw new IllegalStateException(
          "manifest '" + m.name() + "' resolution has no identity columns — validate before compilation");
  }

  /** One UNION ALL branch per source, each projecting the full canonical column list. */
  private String unifiedCte(EntityManifest m, List<String> canon, Sources sources) {
    StringBuilder cte = new StringBuilder();
    for (int i = 0; i < m.sources().size(); i++) {
      if (i > 0) cte.append("\nUNION ALL\n");
      appendSourceBranch(cte, m, m.sources().get(i), i, canon, sources);
    }
    return cte.toString();
  }

  private void appendSourceBranch(StringBuilder cte, EntityManifest m, EntityManifest.Source s,
                                  int ordinal, List<String> canon, Sources sources) {
    Map<String, String> canonToSrc = validatedCanonToSrc(m, s);

    cte.append("SELECT ").append(ordinal).append("::int AS _ord, ")
       .append(quoteLiteral(s.table())).append("::text AS _src");
    appendCanonicalProjections(cte, m, s, canonToSrc, canon, "", sources);
    cte.append(sourceRows(s, matchKey(s, canonToSrc, m.match()), sources));
  }

  /** What a source branch reads, whole: the source's current rows ({@link #current}) that carry a whole match key. */
  private static String sourceRows(EntityManifest.Source s, List<String> key, Sources sources) {
    return keyRows(current(s.table(), key.stream().map(k -> quoteIdent(k)).toList(), sources, s.latestBy(), null),
        s, key, sources) + ownPlainRows(s.table(), sources, s.latestBy(), "");
  }

  /**
   * The rows of {@code relation} that carry a whole match key of {@code s}. The view's branches and {@link #keysPage}'s
   * are this one string, so a change to the key filter reaches both.
   */
  private static String keyRows(String relation, EntityManifest.Source s, List<String> key, Sources sources) {
    return " FROM " + relation + key.stream().map(k -> keyed(quoteIdent(k), sources.typeOf(s.table(), k)))
        .collect(Collectors.joining(" AND ", " WHERE ", ""));
  }

  /**
   * #2789, the one rule of what a key is: a value, and not only spaces — an empty text is no key either, as a Workflow
   * reads its documents'. Without it every row of spaces was one row of the Entity. Asked of {@code expression}, one
   * column of a match key or an identity, by every reader that takes keys from the sources rather than from the view; a
   * composite key is one when each of its columns is.
   */
  public static String keyed(String expression) {
    return expression + " IS NOT NULL AND btrim((" + expression + ")::text) <> ''";
  }

  /** Whether each of {@code expressions}, a whole match key, is there ({@link #keyed(String)}). */
  public static String keyed(List<String> expressions) {
    return expressions.stream().map(e -> keyed("(" + e + ")")).collect(Collectors.joining(" AND "));
  }

  /** {@link #keyed(String)}, of a source column of {@code sourceType} ({@link Sources#typeOf}): a date or a number is never blank. */
  private static String keyed(String column, String sourceType) {
    return sourceType == null ? keyed(column) : column + " IS NOT NULL";
  }

  /** {@link #keyed(String)} of a value already read, as text. */
  public static boolean isKey(String value) {
    return value != null && !value.chars().allMatch(c -> c == ' ');
  }

  /** {@link #keyed(String)}'s own condition, as the database prints it in a view's definition. */
  private static final String BLANK_KEY_LEFT_OUT = " AND \\(btrim\\([^<]*\\) <> ''::text\\)";

  /**
   * Whether {@code entity}'s view as it stands leaves out a key of spaces: not one an earlier hub compiled, until
   * {@link StoredViewUpgrade} replaces it. Read off the view, so it is the rule of the very rows a transaction reads that
   * holds the view's lock. Says nothing of a key of dates and numbers alone, which is never blank.
   */
  static boolean blankIsNoKey(Connection c, String entity) {
    return Jdbc.exists(c, "EntityViewCompiler.blankIsNoKey", "SELECT 1 WHERE pg_get_viewdef(to_regclass(?)) ~ ?", ps -> {
      ps.setString(1, viewName(entity));
      ps.setString(2, BLANK_KEY_LEFT_OUT);
    });
  }

  /**
   * The rows of {@code s} the view leaves out for want of the key column {@code column}, for who counts them (#2720), by the
   * rule the view applies ({@link #blankIsNoKey}): a row it reads is not one it leaves out.
   */
  static String missingKey(EntityManifest.Source s, Sources sources, String column, boolean blankIsNoKey) {
    // of a date or a number, its plain form: an index on the key serves it
    return blankIsNoKey && sources.typeOf(s.table(), column) == null ? "(" + keyed(quoteIdent(column)) + ") IS NOT TRUE"
        : quoteIdent(column) + " IS NULL";
  }

  /** The physical column of {@code s} mapped to the canonical column {@code canonical}; null when the source maps none. */
  public static String sourceColumn(EntityManifest m, EntityManifest.Source s, String canonical) {
    return validatedCanonToSrc(m, s).get(canonical);
  }

  /** A canonical column on one source as the view aligns it: its expression, and the type the view gives it (null: text). */
  public record Aligned(String expression, String type) {}

  /** {@code canonical} on {@code s} as the view aligns it (#2288), or null when the source does not map it. */
  public static Aligned aligned(EntityManifest m, Sources sources, EntityManifest.Source s, String canonical) {
    String phys = validatedCanonToSrc(m, s).get(canonical);
    if (phys == null) return null;
    String fused = fusedType(m, sources, canonical);
    // unqualified, as a reading before reads the source's own row (#2436); in the column's unit (#2480)
    return new Aligned(SourceUnits.converted(sources.vocabulary(), m, s, canonical,
        aligned(quoteIdent(phys), sources.typeOf(s.table(), phys), fused, m.sqlZone()), ""), fused);
  }

  /** Shared null/blank guards, same defensive posture for both the match and the resolved branch. */
  static Map<String, String> validatedCanonToSrc(EntityManifest m, EntityManifest.Source s) {
    if (s == null)
      throw new IllegalStateException("manifest '" + m.name() + "' has a null source entry — validate before compilation");
    if (Text.blank(s.table()))
      throw new IllegalStateException("a source has a null/blank table — validate before compilation");
    if (s.map() == null)
      throw new IllegalStateException("source '" + s.table()
          + "' has a null map — manifest must be validated (EntityManifestParser) before compilation");

    Map<String, String> canonToSrc = new HashMap<>();
    for (Map.Entry<String, String> e : s.map().entrySet()) canonToSrc.put(e.getValue(), e.getKey());
    return canonToSrc;
  }

  /**
   * Every canonical column, projected from its physical source column or NULL when unmapped.
   * {@code qualifier} prefixes each physical column ({@code ""} when the source is the only relation).
   */
  private void appendCanonicalProjections(StringBuilder cte, EntityManifest m, EntityManifest.Source s,
                                          Map<String, String> canonToSrc, List<String> canon, String qualifier,
                                          Sources sources) {
    for (String c : canon) {
      cte.append(", ").append(projected(m, s, canonToSrc, c, qualifier, sources)).append(" AS ").append(quoteIdent(c));
    }
    // #2480: per column whose unit some source reads per row, this row's unit when it converts into none
    List<String> perRow = SourceUnits.perRow(m);
    List<String> slots = unitsSlots(m, perRow.size());
    for (int i = 0; i < perRow.size(); i++)
      cte.append(", ").append(SourceUnits.unconvertible(sources.vocabulary(), m, s, perRow.get(i), qualifier)).append(" AS ")
          .append(quoteIdent(slots.get(i)));
  }

  /** One canonical column on one source, as the fusion reads it: aligned, in the column's unit; NULL when unmapped. */
  static String projected(EntityManifest m, EntityManifest.Source s, Map<String, String> canonToSrc, String c,
                          String qualifier, Sources sources) {
    String fused = fusedType(m, sources, c);
    String srcCol = canonToSrc.get(c);
    if (srcCol == null) return "NULL::" + (fused == null ? "text" : fused);
    return SourceUnits.converted(sources.vocabulary(), m, s, c,
        typed(qualifier + quoteIdent(srcCol), sources.typeOf(s.table(), srcCol), fused, m.sqlZone()), qualifier);
  }

  /**
   * The {@code unified} columns holding each per-row column's unconverted unit: positional, never a name — and none a
   * canonical column of {@code m} takes (#2488: a source may map {@code _u0}, so the prefix takes one more {@code _}).
   */
  private static List<String> unitsSlots(EntityManifest m, int count) {
    Set<String> canonical = new HashSet<>(m.fusedColumns());
    String prefix = "_u";
    while (true) {
      String p = prefix;
      List<String> slots = IntStream.range(0, count).mapToObj(i -> p + i).toList();
      if (slots.stream().noneMatch(canonical::contains)) return slots;
      prefix = "_" + prefix;
    }
  }

  /**
   * #2480: {@code _units}, per column whose unit a source reads per row, the units as written that converted into none,
   * {@code {}} when every one did. Appended only to the view of an Entity that reads a unit per row.
   */
  private static void appendUnitsLedger(StringBuilder sel, EntityManifest m) {
    List<String> perRow = SourceUnits.perRow(m);
    if (perRow.isEmpty()) return;
    List<String> slots = unitsSlots(m, perRow.size());
    sel.append(", jsonb_strip_nulls(jsonb_build_object(");
    for (int i = 0; i < perRow.size(); i++) {
      String slot = quoteIdent(slots.get(i));
      if (i > 0) sel.append(", ");
      sel.append(quoteLiteral(perRow.get(i))).append(", to_jsonb(array_agg(DISTINCT ").append(slot)
          .append(") FILTER (WHERE ").append(slot).append(" IS NOT NULL))");
    }
    sel.append(")) AS ").append(quoteIdent(SourceUnits.UNITS));
  }

  /**
   * The source's physical match columns, in match order — each branch keeps only rows where they are all there
   * ({@link #keyed}): a NULL match key would fold every source into one NULL-key group, a blank one into one of spaces. The
   * parser guarantees each source maps every match column; failing fast here says so if it did not.
   */
  private static List<String> matchKey(EntityManifest.Source s, Map<String, String> canonToSrc, List<String> match) {
    List<String> key = new ArrayList<>();
    for (String mc : match) {
      String srcMatchCol = canonToSrc.get(mc);   // physical column name in THIS source
      if (srcMatchCol == null)
        throw new IllegalStateException("source '" + s.table() + "' does not map the match column '"
            + mc + "' — manifest must be validated before compilation");
      key.add(srcMatchCol);
    }
    return key;
  }

  // -------------------------------------------------------------------------------------------
  // resolution: projection (#618, design doc §8).
  // -------------------------------------------------------------------------------------------

  /** One UNION ALL branch per source, each LEFT JOINing the crosswalk on its own identity column. */
  private String unifiedCteResolved(EntityManifest m, List<String> canon, Sources sources) {
    StringBuilder cte = new StringBuilder();
    for (int i = 0; i < m.sources().size(); i++) {
      if (i > 0) cte.append("\nUNION ALL\n");
      appendResolvedSourceBranch(cte, m, m.sources().get(i), i, canon, sources);
    }
    return cte.toString();
  }

  /**
   * Same shape as {@link #appendSourceBranch}, plus a per-row {@code _source_id} (this source's
   * declared identity value) and a {@code LEFT JOIN core.entity_identity} exposing {@code
   * _entity_id}/{@code _resolution}. An INNER join would silently drop a row nothing has resolved
   * yet — the whole reason this is a LEFT join (design doc §8, and #618's acceptance: unresolved
   * rows must not vanish).
   *
   * <p>The source is aliased {@code s} and every physical column is read as {@code s."col"} (#967):
   * unqualified, a source column named like one of {@code ei}'s own ({@code state}, {@code source},
   * {@code source_id}, {@code created_at}…) is ambiguous and the CREATE VIEW fails.
   */
  private void appendResolvedSourceBranch(StringBuilder cte, EntityManifest m, EntityManifest.Source s,
                                          int ordinal, List<String> canon, Sources sources) {
    Map<String, String> canonToSrc = validatedCanonToSrc(m, s);
    String column = m.resolution().physicalIdentityColumn(s);
    String key = quoteIdent(column);
    String identity = "s." + key;

    cte.append("SELECT ").append(ordinal).append("::int AS _ord, ")
       .append(quoteLiteral(s.table())).append("::text AS _src, ")
       .append(identity).append("::text AS ").append(quoteIdent("_source_id"));
    appendCanonicalProjections(cte, m, s, canonToSrc, canon, "s.", sources);
    cte.append(", ei.entity_id AS ").append(quoteIdent("_entity_id"))
       .append(", ei.state AS ").append(quoteIdent("_resolution"));
    cte.append(" FROM ").append(current(s.table(), List.of(key), sources, null, "s"))
       .append(identityJoin(m, s, identity)).append(" AND ei.").append(TenantRlsScope.OWN_ROWS);
    cte.append(" WHERE ").append(keyed(identity, sources.typeOf(s.table(), column)))
       .append(ownPlainRows(s.table(), sources, null, "s."));
  }

  /** The crosswalk of a source row, {@code ei}, by its {@code identity}: absent while nothing resolved it. */
  static String identityJoin(EntityManifest m, EntityManifest.Source s, String identity) {
    return " LEFT JOIN core.entity_identity ei ON ei.entity_type = " + quoteLiteral(m.name().toLowerCase(Locale.ROOT))
        + " AND ei.source = " + quoteLiteral(s.table()) + " AND ei.source_id = " + identity + "::text";
  }

  /**
   * The resolved view's group of a source row joined to its crosswalk ({@link #identityJoin}): its canonical id, or its own
   * address ({@link #SOURCE_HANDLE}) while nothing resolved it. The view's side is {@code coalesce(_entity_id::text, _handle)}.
   */
  static String resolvedGroup(EntityManifest.Source s, String identity) {
    return "coalesce(ei.entity_id::text, " + quoteLiteral(s.table() + ":") + " || " + identity + "::text)";
  }

  /** A source row's address, {@code <table>:<identity>} — the group key of an unresolved row and its {@code _handle}. */
  private static final String SOURCE_HANDLE = quoteIdent("_src") + " || ':' || " + quoteIdent("_source_id");

  /**
   * Every canonical column goes through the same representative/conflicts machinery as v1's
   * non-match columns — an empty match set, reusing {@link #outerSelect}'s per-column shape rather
   * than a second copy. The group key is {@code coalesce(_entity_id::text, _src || ':' ||
   * _source_id)}: a resolved row's group is its canonical id, and an unresolved row is a group of
   * one so it neither vanishes (an INNER join would drop it) nor collapses into every other
   * unresolved row (a bare {@code GROUP BY _entity_id} would fold every NULL together — the same
   * defect {@link #matchKey} already guards against for a NULL match key).
   */
  private String outerSelectResolved(EntityManifest m, List<String> canon, Map<String, Fusion> fusions) {
    StringBuilder sel = new StringBuilder("SELECT ");
    // Postgres has no built-in MAX/MIN aggregate for uuid, and this reuses the exact same
    // representative pattern as every canonical column below rather than a second mechanism —
    // constant within a group by construction (see class javadoc above), so first-non-null wins.
    sel.append("(array_agg(").append(quoteIdent("_entity_id")).append(" ORDER BY _ord) FILTER (WHERE ")
       .append(quoteIdent("_entity_id")).append(" IS NOT NULL))[1] AS ").append(quoteIdent("_entity_id"))
       .append(", (array_agg(").append(quoteIdent("_resolution")).append(" ORDER BY _ord) FILTER (WHERE ")
       .append(quoteIdent("_resolution")).append(" IS NOT NULL))[1] AS ").append(quoteIdent("_resolution"));
    // The address of a group nothing has resolved (#928): the very coalesce fallback below. Every row of
    // such a group shares one (_src, _source_id), so min() is that pair; a resolved group has none.
    sel.append(", min(").append(SOURCE_HANDLE).append(") FILTER (WHERE ")
       .append(quoteIdent("_entity_id")).append(" IS NULL) AS ").append(quoteIdent("_handle"));
    for (String c : canon) {
      sel.append(", ").append(fusions.get(c).representative(c)).append(" AS ").append(quoteIdent(c));
    }
    appendConflictsLedger(sel, canon, Set.of(), fusions);
    appendUnitsLedger(sel, m);
    sel.append(" FROM unified GROUP BY coalesce(").append(quoteIdent("_entity_id")).append("::text, ")
       .append(SOURCE_HANDLE).append(")");
    return sel.toString();
  }

  /** Match keys as-is, one representative per other column, the conflicts ledger, then the GROUP BY. */
  private String outerSelect(EntityManifest m, List<String> canon, Set<String> matchSet, List<String> match,
                             Map<String, Fusion> fusions) {
    StringBuilder sel = new StringBuilder("SELECT ");
    boolean first = true;
    for (String c : canon) {
      if (!first) sel.append(", ");
      first = false;
      if (matchSet.contains(c)) {
        sel.append(quoteIdent(c));
      } else {
        sel.append(fusions.get(c).representative(c)).append(" AS ").append(quoteIdent(c));
      }
    }
    sel.append(", ").append(canonicalKeyExpression(match));
    appendConflictsLedger(sel, canon, matchSet, fusions);
    appendUnitsLedger(sel, m);
    sel.append(" FROM unified GROUP BY ");
    for (int i = 0; i < match.size(); i++) {
      if (i > 0) sel.append(", ");
      sel.append(quoteIdent(match.get(i)));
    }
    return sel.toString();
  }

  /**
   * Mirrors {@link io.lumnik.hub.search.mark.MatchKeyEncoding#encode} exactly:
   * "<n>|<len1>:<v1>|<len2>:<v2>|…", octet_length() standing in for Java's UTF-8 byte length. Built
   * once per view, over the match columns in their declared order — the same order MatchKeyEncoding's
   * caller must use when re-encoding a candidate row's tuple for comparison (#671 design doc §1).
   * Each column is cast to {@code ::text} at the point of use (Copilot review, #671): a match column
   * the sources hold as a date or a timestamp is typed in the {@code unified} CTE (#1325), and its key
   * is that aligned value's text — the text the search marks write from each source through
   * {@link #matchKeyExpressions}, both in UTC.
   *
   * <p>No aggregation needed — {@code GROUP BY match} already makes every match column functionally
   * single-valued per group, so this is a plain expression over already-grouped columns, valid under
   * Postgres's functional-dependency rule for {@code GROUP BY}.
   *
   * <p>Appended unconditionally to every {@code match:} entity's view, whether or not any {@code
   * SearchIndex} ever ends up declared over it (code review, #671): making it conditional would need
   * the view recompiled on every SearchIndex apply/delete against this entity, a coupling the design
   * doc never introduces elsewhere. Deliberately left as-is — {@code GROUP BY} means Postgres cannot
   * prune this expression when a reader's own query doesn't select it, but the expression itself is a
   * handful of {@code octet_length}/concat calls per row, cheap next to the view's own conflicts-ledger
   * JSON building and multi-source UNION, both already unconditional for the exact same reason.
   */
  private static String canonicalKeyExpression(List<String> match) {
    StringBuilder expr = new StringBuilder("(").append(match.size()).append("::text");
    for (String col : match) {
      String q = quoteIdent(col) + "::text";
      expr.append(" || '|' || octet_length(").append(q).append(")::text || ':' || ").append(q);
    }
    expr.append(") AS ").append(quoteIdent("_canonical_key"));
    return expr.toString();
  }

  /** Per non-match column: the differing values, with their source, only when there IS a difference. */
  private void appendConflictsLedger(StringBuilder sel, List<String> canon, Set<String> matchSet, Map<String, Fusion> fusions) {
    sel.append(", jsonb_strip_nulls(jsonb_build_object(");
    boolean firstConf = true;
    for (String c : canon) {
      if (matchSet.contains(c)) continue;
      if (!firstConf) sel.append(", ");
      firstConf = false;
      sel.append(quoteLiteral(c)).append(", ").append(fusions.get(c).ledger(c));
    }
    sel.append(")) AS ").append(quoteIdent("_conflicts"));
  }

  /**
   * How one canonical column is fused: its {@code type} ({@link #fusedType}, null for text) and, for a column whose
   * sources hold days beside times (#1327), the ordinals of the sources that hold times; null otherwise. A source that
   * only knows the day cannot contradict an hour: such a column disagrees when its times differ among themselves, or
   * when its values do not all fall on one UTC day, and its value is a time before a day. The source's TYPE decides,
   * never a value at midnight: a time at 00:00 is a time. {@code preferred} is the ordinal of the source the column's
   * {@code prefer} names (#1379), null when it names none. {@code compared} is false for a {@code conflicts: false}
   * column (#1449): same value rule, no ledger. {@code holders} has one entry per source, by ordinal: its table when
   * it maps the column, null when it does not (#2159).
   */
  record Fusion(String type, List<Integer> timeSources, Integer preferred, boolean compared, String zone,
                List<String> holders) {

    /**
     * The one fusion rule for a non-match column's value: the first non-null across the sources, in {@link #ranked}
     * order — the column's preferred source first (#1379), a time before a day when they mix, so a day never hides the
     * hour beside it — and within one source its smallest value. The view and the disputed-rows probe
     * ({@link #probeRelation}) both render it here.
     *
     * <p>No ordered aggregate (#2159): one {@code min} per source, which ignores NULL and orders by the column's
     * collation as {@code ORDER BY} would, then the first that is not NULL.
     */
    String representative(String c) {
      String col = quoteIdent(c);
      return ranked().stream().map(o -> "min(" + col + ") FILTER (WHERE _ord = " + o + ")")
          .collect(Collectors.joining(", ", "COALESCE(", ")"));
    }

    /**
     * The ledger of a non-match column: every source's value, only when the sources DISAGREE (same sharing as
     * above). A typed column (#1325) disagrees by value — the same instant from a date and a timestamp is one
     * value — and its ledger still says each value as text, the form {@code DisputedRows} compares. Beside a day,
     * a time disagrees only on another day (#1327).
     *
     * <p>Since #2159: two distinct values exist exactly when the smallest differs from the largest, so the test is
     * {@code min <> max}. Each source accumulates its values in an array of its own, whose order is not read; only a key that
     * disagrees unnests them, its source and rank written beside them, and sorts them by rank then value — the
     * order of the value shown, so the ledger's first entry is that value. No two arrays are paired by position.
     *
     * <p>{@code ORDER BY _ord}, a no-op inside one source, keeps a read of {@code _conflicts} grouped sorted, never hashed
     * (#2176): parallel, where a filter the planner misestimates made a serial hash look cheaper. Only a column two
     * sources hold carries it: an Entity of one source, read serially, groups faster by hashing. That PostgreSQL never
     * hashes an ordered aggregate is its implementation, not its documentation: {@code EntityFusionGroupingPlanIT} fails
     * the day it does.
     */
    String ledger(String c) {
      if (!compared) return "NULL::jsonb";   // #1449, stripped from _conflicts
      String col = quoteIdent(c);
      String disagree = timeSources == null ? differ(col, "")
          : differ(col, " FILTER (WHERE _ord IN (" + ordinals() + "))")
              + " OR " + differ("(" + col + " AT TIME ZONE " + quoteLiteral(zone) + ")::date", "");
      List<Integer> ranked = ranked();
      String order = ranked.size() > 1 ? " ORDER BY _ord" : "";
      List<String> entries = new ArrayList<>();
      for (int o : ranked) {
        entries.add("SELECT " + quoteLiteral(holders.get(o)) + "::text AS s, " + (entries.size() + 1) + " AS r, unnest(array_agg("
            + col + order + ") FILTER (WHERE _ord = " + o + " AND " + col + " IS NOT NULL)) AS v");
      }
      return "CASE WHEN " + disagree + " THEN (SELECT jsonb_agg(jsonb_build_object('src', s, 'value', "
          + (type != null ? "v::text" : "v") + ") ORDER BY r, v) FROM (" + String.join(" UNION ALL ", entries) + ") t) END";
    }

    private static String differ(String value, String filter) {
      return "min(" + value + ")" + filter + " <> max(" + value + ")" + filter;
    }

    private String ordinals() {
      return timeSources.stream().map(String::valueOf).collect(Collectors.joining(", "));
    }

    /**
     * The ordinals of the sources that map the column, in the order the fusion reads them. The terms are, in order,
     * those of the {@code ORDER BY} the rule had before #2159 — {@code [_ord NOT IN (<time sources>), ][_ord <>
     * <preferred>, ]_ord} — each {@code false} first as a boolean sorts: a time before a day, the preferred source,
     * then the ordinal. {@code EntityFusionRankIT} holds it to PostgreSQL's own sort of that clause.
     */
    List<Integer> ranked() {
      return IntStream.range(0, holders.size()).filter(o -> holders.get(o) != null).boxed()
          .sorted(Comparator.<Integer, Boolean>comparing(o -> timeSources != null && !timeSources.contains(o))
              .thenComparing(o -> preferred != null && !o.equals(preferred))
              .thenComparingInt(o -> o))
          .toList();
    }
  }

  static Fusion fusion(EntityManifest m, Sources sources, String canon) {
    String type = fusedType(m, sources, canon);
    EntityManifest.ColumnMeta meta = m.columns().get(canon);
    // The source's index is its _ord (appendSourceBranch); the parser has already refused an unknown table.
    Integer preferred = meta == null || meta.prefer() == null ? null
        : m.sources().stream().map(EntityManifest.Source::table).toList().indexOf(meta.prefer());
    boolean compared = meta == null || meta.conflicts() == null || meta.conflicts();
    List<String> holders = new ArrayList<>();
    List<Integer> times = new ArrayList<>();
    boolean anyDay = false;
    for (int i = 0; i < m.sources().size(); i++) {
      EntityManifest.Source s = m.sources().get(i);
      String phys = validatedCanonToSrc(m, s).get(canon);
      holders.add(phys == null ? null : s.table());
      if (phys == null) continue;
      if ("date".equals(sources.typeOf(s.table(), phys))) anyDay = true;
      else times.add(i);
    }
    List<Integer> timeSources = "timestamptz".equals(type) && anyDay ? List.copyOf(times) : null;
    return new Fusion(type, timeSources, preferred, compared, m.sqlZone(), Collections.unmodifiableList(holders));
  }
}

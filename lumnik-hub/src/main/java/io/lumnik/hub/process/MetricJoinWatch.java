package io.lumnik.hub.process;

import com.fasterxml.jackson.databind.JsonNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityDefinitionLock;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.JoinedWindows;
import io.lumnik.hub.entity.JoinedWindows.WindowRead;
import io.lumnik.hub.entity.MetricJoinSql;
import io.lumnik.hub.entity.MetricJoiners;
import io.lumnik.hub.entity.MetricJoiners.Joiner;
import io.lumnik.hub.json.JsonNodes;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricReader;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.metric.PeriodColumns.PeriodColumn;
import io.lumnik.hub.process.ProcessManifestStore.OfTenant;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.view.ViewFilter;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * #2288: what a metric's publication does to the row Processes on the Entities that join it. A publication deletes the
 * generation before it, so each join keeps a memory of its own, per tenant ({@code core.metric_join_memory}, V123): each
 * group's key and a digest of the values it maps — kept whether or not a Process watches, so one applied later compares
 * from the result its baseline read. The Entity's apply fills it from the current result when its joins change.
 *
 * <p>On a publication, a group whose values changed, that appeared or that disappeared reaches its rows through the
 * fan-out ({@link MetricReach}), and only those; the memory then moves to the current generation, group by group. A
 * first result, or a new definition, fills the memory whole and silently, and the row Processes on the Entity
 * take a new baseline: what their rows were judged on read another result. Generations in quick succession merge: the
 * current one is compared and read.
 *
 * <p>#2304: a join that maps a window also keeps what a row with no group reads there; the window's bounds, days and
 * coverage, the generation's own, stay out of its groups' digests. A row Process with a {@code roll} reading a window
 * of the metric steps on each publication ({@link RowRoll}), whatever group changed: a period moving back is a silent
 * baseline, a new one under {@code rearm} a run that forgets and decides, what a row with no group reads changing so
 * that a line of its condition can change its verdict ({@link AbsentReplay}) a run that decides, nothing forgotten. A
 * silent baseline begins from each window's anchor in its current generation once the join's memory has taken that
 * generation — the publication's step has run — and from the anchor held otherwise, so the step still to run rolls
 * against it, never swallowed. A door (an apply, an enable) records the current anchors: a period that rolled before
 * it is no new period for the baseline it starts.
 */
@ApplicationScoped
public class MetricJoinWatch {

    static final String NEW_DEFINITION = "a joined metric's definition changed";
    static final String FIRST_RESULT = "a joined metric's first result";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject MetricStore metrics;
    @Inject ProcessClock clock;

    /** The current generation a join reads, its definition version and its windows ({@code jsonb} text, null: none). */
    private record Generation(long id, int definitionVersion, String windows) {}

    /** What a join's memory was last filled from, and what a row with no group read there (null: no window joined). */
    private record Memory(int definitionVersion, long generationId, String absent) {}

    /** A group the publication changed: its key in hex, and its key values as the metric stored them. */
    private record Changed(String hexKey, String groupKey) {}

    /** {@code metric}'s publication for {@code tenant}: every Entity joining it. */
    public void onPublished(long tenant, String metric, long eventId) {
        List<Joiner> joiners = Jdbc.transaction(adminDs, "MetricJoinWatch.joiners", c -> {
            Optional<StoredMetric> stored = metrics.find(c, tenant, metric);
            return stored.isEmpty() ? List.<Joiner>of() : MetricJoiners.of(c, metric, stored.get().owner());
        });
        for (Joiner joiner : joiners) onJoiner(tenant, metric, eventId, joiner.entity());
    }

    private void onJoiner(long tenant, String metric, long eventId, String entityName) {
        String entity = entityName.toLowerCase(Locale.ROOT);
        String view = EntityViewCompiler.VIEW_PREFIX + entity;
        Jdbc.transaction(adminDs, "MetricJoinWatch.compare", c -> {
            // the Entity as its apply left it: an apply changing its joins waits for this, and this for it
            EntityDefinitionLock.shared(c, entity);
            lockMemory(c, tenant, entity, metric);
            // the enabled Processes, read under those locks (#2304): an enable committed before them is reset and stepped
            // here. The enable door takes the Entity's lock shared only, as this does, and not the memory's: the compare
            // does not exclude it, so one committing after this read is not — as for an enable right after the
            // publication: its door records the current anchors (anchorDoor), the period this publication starts is no
            // new one for it, and its own new baseline reads every row; the next publication steps it
            List<StoredProcess> enabled = ProcessManifestStore.enabledOn(c, view, tenant).stream()
                .map(OfTenant::process).toList();
            List<String> processes = enabled.stream().map(StoredProcess::name).toList();
            // #2304: the Processes whose watch may roll, each read again under its watch's lock
            List<StoredProcess> rolling = enabled.stream().filter(p -> p.roll() != null).toList();
            Optional<EntityManifest> stored = MetricJoiners.storedEntity(c, tenant, entity);
            Optional<EntityManifest.MetricJoin> join = stored.flatMap(m -> m.metricJoins().stream()
                .filter(j -> j.metric().equals(metric)).findFirst());
            if (join.isEmpty()) return;   // re-applied without it meanwhile
            // held until this commits: a publication meanwhile waits to delete it, so its points are read whole
            Optional<Generation> current = Jdbc.queryOne(c, "MetricJoinWatch.generation", "SELECT id, definition_version, "
                + "windows::text FROM core.metric_generation WHERE tenant_id = ? AND metric = ? AND current AND joinable "
                + "FOR SHARE", ps -> {
                    ps.setLong(1, tenant);
                    ps.setString(2, metric);
                }, rs -> new Generation(rs.getLong(1), rs.getInt(2), rs.getString(3)));
            if (current.isEmpty()) return;
            Optional<Memory> memory = Jdbc.queryOne(c, "MetricJoinWatch.memory", "SELECT definition_version, generation_id, "
                + "absent::text FROM core.metric_join_memory WHERE tenant_id = ? AND entity = ? AND metric = ?",
                ps -> bindJoin(ps, 1, tenant, entity, metric), rs -> new Memory(rs.getInt(1), rs.getLong(2), rs.getString(3)));
            if (memory.isPresent() && memory.get().generationId() == current.get().id()) return;   // taken already
            // the publication's metric says what a row with no group reads, and which values are a group's; every
            // joined one, which windows a Process that may roll reads
            Map<String, MetricManifest> joined = manifests(c, metrics, tenant, rolling.isEmpty() ? List.of(join.get())
                : stored.get().metricJoins());
            MetricManifest manifest = joined.get(metric);
            String points = pointsByKey(join.get(), manifest, "?");
            String absent = header(c, tenant, entity, metric, current.get(),
                MetricJoinSql.absentObject(join.get(), manifest, "g.windows"));
            // #2839: by what the versions compute, not by their number
            if (memory.isEmpty() || !MetricViewCompiler.sameDefinition(c, metric, memory.get().definitionVersion(),
                    current.get().definitionVersion())) {
                forgetGroups(c, tenant, entity, metric);
                advance(c, tenant, entity, metric, current.get().id(), points, false);   // every group appears: a fill
                String cause = memory.isEmpty() ? FIRST_RESULT : NEW_DEFINITION;
                if (!processes.isEmpty() && rolling.isEmpty()) RowWatchStore.resetAllOn(c, tenant, view, cause);
                else if (!processes.isEmpty()) {
                    // each rolling Process's anchors set by its watch's reset, one write of each watch (ruling 28); a
                    // watch of another, by its name, is read no further
                    Set<String> rollingNow = rolling.stream().map(StoredProcess::name).collect(Collectors.toSet());
                    RowWatchStore.resetAllOn(c, tenant, view, cause, held -> !rollingNow.contains(held.name()) ? null
                        : baselineAnchors(c, view, stored.get(), joined, held));
                }
                return;
            }
            List<Changed> changed = advance(c, tenant, entity, metric, current.get().id(), points, true);
            // neither a roll nor a replay needs a changed group: each Process steps before the return below
            Set<String> started = rolling.isEmpty() ? Set.of() : roll(c, tenant, view, metric, eventId, stored.get(),
                joined, rolling, json(memory.get().absent()), json(absent), json(current.get().windows()), clock.now());
            if (changed.isEmpty() || processes.isEmpty()) return;
            for (MetricReach reach : MetricReach.of(stored.get(), EntityViewCompiler.sources(c, stored.get()))) {
                if (!reach.metric().equals(metric)) continue;
                // one read per value of the reach's column: groups sharing it reach the same rows
                Map<String, Changed> byValue = new LinkedHashMap<>();
                for (Changed g : changed) byValue.putIfAbsent(reach.valueOf(g.groupKey()), g);
                List<String> targets = byValue.values().stream().map(g -> reach.workTarget(g.hexKey())).toList();
                List<String> groupKeys = byValue.values().stream().map(Changed::groupKey).toList();
                // a run just started reads every row: no fan-out for it
                for (String process : processes)
                    if (!started.contains(process))
                        LookupFanOut.enqueueAll(c, tenant, process, eventId, targets, groupKeys);
            }
        });
    }

    /**
     * #2304: the step of each enabled row Process with a {@code roll} that reads a window of {@code metric}, its row then
     * its watch held ({@link #lockedRowProcess}) in Process-name order, as a reset of the view's watches and every
     * evaluation take the watches — never in a circle. Only those: a Process that reads none of the metric's windows as
     * {@code rolling} read it, before its lock, is not held, so the evaluations and runs of one on another metric's
     * window never wait for this publication; one that does is read again under the lock. {@code absentBefore} and
     * {@code absentNow} are what a row with no group read of the join before this publication and reads after it, each
     * null for nothing; {@code windows} are its generation's. Returns the Processes whose run starts here: the point
     * fan-out skips them.
     */
    private static Set<String> roll(Connection c, long tenant, String view, String metric, long eventId,
                                    EntityManifest entity, Map<String, MetricManifest> joined,
                                    List<StoredProcess> rolling, JsonNode absentBefore, JsonNode absentNow,
                                    JsonNode windows, Instant at) {
        Set<String> started = new HashSet<>();
        Map<String, StoredProcess> byName = new TreeMap<>();
        for (StoredProcess p : rolling) byName.put(p.name(), p);
        for (StoredProcess read : byName.values()) {
            Reads before = Reads.of(entity, read, joined);
            if (!before.anyOf(metric)) continue;
            String name = read.name();
            Optional<Locked> locked = lockedRowProcess(c, tenant, name,
                s -> s.enabled() && s.roll() != null && view.equals(s.onTable()));
            if (locked.isEmpty()) continue;
            UUID id = locked.get().id();
            RowWatchStore.Watch held = locked.get().watch();
            StoredProcess p = locked.get().process();
            // what it reads as read before the lock, unless it was applied again meanwhile
            Reads reads = p.revision() == read.revision() ? before : Reads.of(entity, p, joined);
            if (!reads.anyOf(metric)) continue;
            List<RowAnchor> now = reads.windows().stream().map(r -> new RowAnchor(r.metric(), r.entry(),
                r.metric().equals(metric) ? RowAnchor.startIn(windows, r.entry()) : null)).toList();
            // only the condition can replay: a message or a field reading a changed column is followed by no transition
            RowRoll.Next next = RowRoll.step(held.anchors(), now, p.roll(), AbsentReplay.replayed(entity, reads.conds(),
                metric, joined.get(metric), absentBefore, absentNow, reads.windows(), at));
            List<RowAnchor> anchors = next.anchors();
            switch (next.action()) {
                case BACK -> {
                    RowWatchStore.reset(c, tenant, id, held.fingerprint(), next.cause());
                    anchors = anchorRun(c, tenant, entity.name(), reads.windows(), anchors);
                    started.add(name);
                }
                case REARM -> {
                    RowWatchStore.rearm(c, tenant, id, held.fingerprint(), next.cause(), eventId);
                    started.add(name);
                }
                case REPLAY -> {
                    if (RowWatchStore.replayOrOwe(c, tenant, id, held.phase(), held.fingerprint(), next.cause(), eventId))
                        started.add(name);
                }
                case CONTINUE, RECORD, NONE -> { }
            }
            record(c, tenant, id, held.anchors(), anchors);
        }
        return started;
    }

    /** What a rolling Process reads (#2304): its condition, parsed once, and the windows it reads, in its order. */
    private record Reads(List<ViewFilter> conds, List<WindowRead> windows) {

        /** What {@code p} reads of {@code entity}'s joins, the windows in the order it cites them, each once. */
        static Reads of(EntityManifest entity, StoredProcess p, Map<String, MetricManifest> joined) {
            ProcessConsumer.Rule rule = ProcessConsumer.Rule.of(p);
            return new Reads(rule.conds(), JoinedWindows.read(entity, rule.columnsRead(), joined));
        }

        /** Whether one of the windows read is {@code metric}'s. */
        boolean anyOf(String metric) {
            return windows.stream().anyMatch(r -> r.metric().equals(metric));
        }
    }

    /** A row Process's watch, held ({@link RowWatchStore#lock}), with its id and the Process as stored now. */
    private record Locked(UUID id, RowWatchStore.Watch watch, StoredProcess process) {}

    /**
     * The tenant's row Process {@code name}, its row held key share, then its watch — the order every door takes them in
     * (a delete holds the row, then its cascade the watch; an apply writes the row, then locks the watch), so a step
     * that later writes its fan-out, whose key reads the row, never waits on a row while holding a watch a door awaits
     * (ruling 27) — in the order the caller takes them, and the Process read again under the hold, as stored now (an
     * apply holds the watch to write its anchors); empty when it has no watch, or {@code keep} does not keep it.
     */
    private static Optional<Locked> lockedRowProcess(Connection c, long tenant, String name,
                                                     Predicate<StoredProcess> keep) {
        return RowWatchStore.keySharedRowProcessId(c, tenant, name).flatMap(id -> RowWatchStore.lock(c, tenant, id)
            .flatMap(w -> RowWatchStore.storedProcess(c, tenant, id).filter(keep).map(p -> new Locked(id, w, p))));
    }

    /**
     * The anchors a reset of the view's watches sets on {@code held}, a watch it holds, for its baseline to begin from
     * (#2304) — in the reset's own statement, so the watch is written once (ruling 28). Its Process as stored now, of
     * the watch's own tenant, still enabled on the view with a roll (a reset leaves a disabled one's watch as it is,
     * anchors included); null for any other, whose anchors are kept. The watches are those the reset locked, never names
     * read before it.
     */
    private static List<RowAnchor> baselineAnchors(Connection c, String view, EntityManifest entity,
                                                   Map<String, MetricManifest> joined, RowWatchStore.HeldWatch held) {
        return RowWatchStore.storedProcess(c, held.tenant(), held.process())
            .filter(p -> p.enabled() && p.roll() != null && view.equals(p.onTable()))
            .map(p -> anchorRun(c, held.tenant(), entity.name(), Reads.of(entity, p, joined).windows(), held.anchors()))
            .orElse(null);
    }

    /**
     * The anchors a silent run begins from (#2304), the one place they are chosen, whatever reset its watch — an
     * apply, an enable, an Entity's apply, a heal, a restart, a period moving back, a fill: each of {@code reads} at
     * its anchor in the current generation once {@code entity}'s join of its metric has taken that generation, the
     * watch stepped by it; otherwise at the one {@code from} holds, so the publication whose step has not run yet is
     * stepped against it — under {@code rearm} a rearm, which the run becomes — never swallowed.
     *
     * <p>A run's first page asks it ({@link #runAnchors}). A step that resets a watch
     * itself — a period moving back, a fill — asks it at once, in its own transaction: a publication stepped after it
     * and before that first page is stepped against the anchors the run begins from, never those of before the reset.
     */
    private static List<RowAnchor> anchorRun(Connection c, long tenant, String entity, List<WindowRead> reads,
                                             List<RowAnchor> from) {
        return RowRoll.moved(from, stepped(c, tenant, entity, reads));
    }

    /**
     * {@link #anchorRun(Connection, long, String, List, List) anchorRun} as a silent run's first page asks it: of
     * {@code process} as stored now, its watch held by the page with the anchors {@code held}. Written by the page in the
     * renewal of its watch, one write (ruling 28). Empty for a Process on a table, or gone: the anchors are kept.
     */
    Optional<List<RowAnchor>> runAnchors(Connection c, long tenant, UUID process, List<RowAnchor> held) {
        return RowWatchStore.storedProcess(c, tenant, process).flatMap(p -> windowsRead(c, tenant, p).map(reads ->
            anchorRun(c, tenant, EntityViewCompiler.entityNameFromView(p.onTable()), reads, held)));
    }

    /**
     * The anchors a door records on a watch it holds (#2304) — an apply, an enable — the one exception to
     * {@link #anchorRun(Connection, long, String, List, List) anchorRun}'s gate: each of {@code reads} at its anchor in
     * the current generation, whether or not that publication's step has run, so a period that rolled before the door
     * is no new period for what it starts. {@code reset}: a new baseline begins from them; otherwise (an apply keeping
     * its baseline) the watch keeps its own, a window it starts reading at its anchor now.
     */
    static void anchorDoor(Connection c, long tenant, UUID process, List<WindowRead> reads, List<RowAnchor> held,
                           boolean reset) {
        List<RowAnchor> now = current(c, tenant, reads);
        record(c, tenant, process, held, reset ? RowRoll.moved(held, now) : RowRoll.kept(held, now));
    }

    /** The windows {@code p} reads of its Entity's joins, as stored; none to record for a Process on a table. */
    Optional<List<WindowRead>> windowsRead(Connection c, long tenant, StoredProcess p) {
        String entity = EntityViewCompiler.entityNameFromView(p.onTable());
        Optional<EntityManifest> stored = entity == null ? Optional.empty() : MetricJoiners.storedEntity(c, tenant, entity);
        return stored.map(m -> Reads.of(m, p, manifests(c, metrics, tenant, m.metricJoins())).windows());
    }

    /** {@code anchors} written on the watch, whose anchors are {@code held}, when they differ. */
    private static void record(Connection c, long tenant, UUID process, List<RowAnchor> held, List<RowAnchor> anchors) {
        if (!anchors.equals(held)) RowWatchStore.anchor(c, tenant, process, anchors);
    }

    /**
     * Each of {@code reads} at its anchor in the tenant's current generation of its metric, in order; a start null where
     * that generation has none of it (no result, no coverage). Each metric read once.
     */
    private static List<RowAnchor> current(Connection c, long tenant, List<WindowRead> reads) {
        return anchors(c, tenant, reads, generation -> true);
    }

    /**
     * {@link #current}, a start null too where {@code entity}'s join of the metric has not taken its current generation
     * yet — the memory, which the step of each publication moves under the watches' lock, names another: that step has
     * not run (#2304).
     */
    private static List<RowAnchor> stepped(Connection c, long tenant, String entity, List<WindowRead> reads) {
        return anchors(c, tenant, reads, generation -> Jdbc.queryOne(c, "MetricJoinWatch.taken", "SELECT 1 FROM "
                + "core.metric_join_memory WHERE tenant_id = ? AND entity = ? AND metric = ? AND generation_id = ?",
            ps -> {
                bindJoin(ps, 1, tenant, entity.toLowerCase(Locale.ROOT), generation.metric());
                ps.setLong(4, generation.id());
            }, rs -> true).isPresent());
    }

    /** A current generation of a metric, as a window's anchor is read from it. */
    private record Current(String metric, long id, JsonNode windows) {}

    /** {@code reads} at their anchors in the current generations {@code read} keeps; each metric read once. */
    private static List<RowAnchor> anchors(Connection c, long tenant, List<WindowRead> reads, Predicate<Current> read) {
        return anchors(reads, metric -> MetricReader.joinedGeneration(c, tenant, metric)
            .map(g -> new Current(metric, g.id(), g.windows())).filter(read).map(Current::windows));
    }

    /**
     * {@code reads} at their anchors in the windows {@code windowsOf} gives of a metric, empty for one with no
     * generation to read; each metric asked once, whatever the answer.
     */
    static List<RowAnchor> anchors(List<WindowRead> reads, Function<String, Optional<JsonNode>> windowsOf) {
        Map<String, Optional<JsonNode>> windows = new HashMap<>();
        List<RowAnchor> anchors = new ArrayList<>();
        for (WindowRead r : reads) {
            JsonNode of = windows.computeIfAbsent(r.metric(), windowsOf).orElse(null);
            anchors.add(new RowAnchor(r.metric(), r.entry(), RowAnchor.startIn(of, r.entry())));
        }
        return anchors;
    }

    /**
     * The metrics {@code joins} read, as {@code tenant} reads them, by name: the one reader of them, for the door that
     * records a Process's anchors and the watch that steps it alike (#2304). One it reads none of, or cannot parse, is
     * left out: a door refuses a Process reading one of its columns (fail closed), a watch reads its windows as none.
     */
    static Map<String, MetricManifest> manifests(Connection c, MetricStore store, long tenant,
                                                 List<EntityManifest.MetricJoin> joins) {
        Map<String, MetricManifest> joined = new HashMap<>();
        for (EntityManifest.MetricJoin j : joins)
            store.find(c, tenant, j.metric()).ifPresent(stored -> {
                try {
                    joined.put(j.metric(), MetricManifestParser.INSTANCE.parse(stored.yaml()));
                } catch (IllegalArgumentException unparsable) {
                    // left out, as said above
                }
            });
        return joined;
    }

    /** A {@code jsonb} column's text, parsed: a generation's windows, a memory's absent; null for none. */
    private static JsonNode json(String stored) {
        return JsonNodes.readStored(stored, "a stored jsonb is not JSON");   // read as jsonb::text
    }

    /**
     * The memory of every tenant's join of {@code entity} filled again from each one's current result (its joins
     * changed on its apply): what the new baselines read, and what the next publication is compared with. {@code metrics}
     * are the joined metrics' manifests by name, which say what a row with no group reads of a window (#2304).
     */
    public static void refill(Connection c, String entity, List<EntityManifest.MetricJoin> joins,
                              Map<String, MetricManifest> metrics) {
        String name = entity.toLowerCase(Locale.ROOT);
        forget(c, name);
        // one statement: the groups are those of the generations the headers name, one snapshot, whatever publishes meanwhile
        for (EntityManifest.MetricJoin j : joins) {
            MetricManifest metric = metrics.get(j.metric());
            Jdbc.update(c, "MetricJoinWatch.refill", ("WITH h AS (INSERT INTO core.metric_join_memory (tenant_id, entity, "
                + "metric, definition_version, generation_id, absent) SELECT tenant_id, ?, metric, definition_version, id, "
                + "%s FROM core.metric_generation WHERE metric = ? AND current AND joinable RETURNING tenant_id, "
                + "generation_id) INSERT INTO core.metric_join_group (tenant_id, entity, metric, join_key, group_key, "
                + "values_digest) SELECT h.tenant_id, ?, ?, p.join_key, p.group_key, p.vd FROM h, LATERAL (%s) p")
                .formatted(MetricJoinSql.absentObject(j, metric, "windows"), pointsByKey(j, metric, "h.generation_id")),
                ps -> {
                    ps.setString(1, name);
                    ps.setString(2, j.metric());
                    ps.setString(3, name);
                    ps.setString(4, j.metric());
                });
        }
    }

    /** Forgets every tenant's memory of {@code entity}'s joins (its joins changed, or it was deleted). */
    public static void forget(Connection c, String entity) {
        Jdbc.update(c, "MetricJoinWatch.forgetEntity", "DELETE FROM core.metric_join_memory WHERE entity = ?",
            ps -> ps.setString(1, entity.toLowerCase(Locale.ROOT)));
    }

    /**
     * One generation's points by key, as the memory holds them: each key once, with its group's key values and the
     * sha256 of the values the join maps, as stored (exact decimals) — what a change is judged by. Two points on one key
     * (the view reads it unknown) are one group of unknown values, a fixed digest: never a change on every publication.
     * {@code generation} is the SQL that names the generation (a parameter, or a column).
     *
     * <p>#2304: a window's bounds, days and coverage are the generation's, the same for every point of it ({@code metric}
     * says which columns they are): they stay out of the digest, or every daily build would reach every group's rows.
     * Their change is judged once per publication, on what a row with no group reads ({@link AbsentReplay}), which a row
     * with a group reads there too. A join that maps none digests what it always did, as does one whose metric is not
     * read ({@code metric} null).
     */
    private static String pointsByKey(EntityManifest.MetricJoin join, MetricManifest metric, String generation) {
        Map<String, PeriodColumn> window = metric == null ? Map.of() : MetricJoiners.windowColumns(join, metric);
        StringBuilder values = new StringBuilder();
        for (Map.Entry<String, String> mapped : join.map().entrySet()) {
            PeriodColumn column = window.get(mapped.getValue());
            if (column != null && column.role().ofTheGeneration()) continue;
            String measure = mapped.getKey();
            values.append(values.isEmpty() ? "" : ", ").append(quoteLiteral(measure)).append(", k.measures -> ")
                .append(quoteLiteral(measure));
        }
        return ("SELECT k.join_key, k.group_key, CASE WHEN k.points = 1 THEN sha256(convert_to(jsonb_build_object(%s)::text, "
            + "'UTF8')) ELSE sha256('unknown'::bytea) END AS vd FROM (SELECT pt.join_key, any_value(pt.group_key) AS "
            + "group_key, any_value(pt.measures) AS measures, count(*) AS points FROM core.metric_point pt WHERE "
            + "pt.generation_id = %s AND pt.join_key IS NOT NULL GROUP BY pt.join_key) k").formatted(values, generation);
    }

    /**
     * The memory moved to {@code generation}, group by group, in one statement over one read of its points: a group whose
     * values changed is rewritten, one that appeared added, one that disappeared removed. Returns them when
     * {@code report}; a fill, over an empty memory, reports nothing.
     */
    private static List<Changed> advance(Connection c, long tenant, String entity, String metric, long generation,
                                         String points, boolean report) {
        return Jdbc.query(c, "MetricJoinWatch.advance", ("WITH n AS (%s), o AS (SELECT join_key, values_digest FROM "
                + "core.metric_join_group WHERE tenant_id = ? AND entity = ? AND metric = ?), ch AS (SELECT "
                + "coalesce(n.join_key, o.join_key) AS join_key, n.group_key, n.vd, o.join_key IS NULL AS appeared FROM n "
                + "FULL JOIN o ON o.join_key = n.join_key WHERE n.vd IS DISTINCT FROM o.values_digest), upd AS (UPDATE "
                + "core.metric_join_group g SET group_key = ch.group_key, values_digest = ch.vd FROM ch WHERE g.tenant_id = ? "
                + "AND g.entity = ? AND g.metric = ? AND g.join_key = ch.join_key AND ch.vd IS NOT NULL), del AS (DELETE FROM "
                + "core.metric_join_group g USING ch WHERE g.tenant_id = ? AND g.entity = ? AND g.metric = ? AND "
                + "g.join_key = ch.join_key AND ch.vd IS NULL RETURNING g.join_key, g.group_key), ins AS (INSERT INTO "
                + "core.metric_join_group (tenant_id, entity, metric, join_key, group_key, values_digest) SELECT ?, ?, ?, "
                + "ch.join_key, ch.group_key, ch.vd FROM ch WHERE ch.appeared) SELECT encode(ch.join_key, 'hex'), "
                + "coalesce(ch.group_key, d.group_key)::text FROM ch LEFT JOIN del d ON d.join_key = ch.join_key WHERE %s")
                .formatted(points, report), ps -> {
                ps.setLong(1, generation);
                bindJoin(ps, 2, tenant, entity, metric);
                bindJoin(ps, 5, tenant, entity, metric);
                bindJoin(ps, 8, tenant, entity, metric);
                bindJoin(ps, 11, tenant, entity, metric);
            }, rs -> new Changed(rs.getString(1), rs.getString(2)));
    }

    /**
     * The memory's header, now the current generation's, with what a row with no group reads there ({@code absent}: its
     * SQL over {@code g}, the generation, #2304). Returns that, as stored.
     */
    private static String header(Connection c, long tenant, String entity, String metric, Generation current,
                                 String absent) {
        return Jdbc.queryOne(c, "MetricJoinWatch.header", ("INSERT INTO core.metric_join_memory (tenant_id, entity, "
                + "metric, definition_version, generation_id, absent) SELECT ?, ?, ?, ?, g.id, %s FROM "
                + "core.metric_generation g WHERE g.id = ? ON CONFLICT (tenant_id, entity, metric) DO UPDATE SET "
                + "definition_version = EXCLUDED.definition_version, generation_id = EXCLUDED.generation_id, "
                + "absent = EXCLUDED.absent RETURNING absent::text").formatted(absent), ps -> {
                    bindJoin(ps, 1, tenant, entity, metric);
                    ps.setInt(4, current.definitionVersion());
                    ps.setLong(5, current.id());
                }, rs -> rs.getString(1)).orElse(null);   // the generation is held: one row, its absent null or not
    }

    private static void lockMemory(Connection c, long tenant, String entity, String metric) {
        Jdbc.advisoryXactLock(c, "MetricJoinWatch.memory", "metric_join_memory:" + tenant + ":" + entity + ":" + metric);
    }

    /**
     * {@code metric} serves no result any more, in any tenant (#2839): what the joins kept of the last one is forgotten. The
     * rows judged meanwhile were judged without it, so its next result is a first one, whatever it computes.
     */
    public static void forgetMetric(Connection c, String metric) {
        Jdbc.update(c, "MetricJoinWatch.forgetMetric", "DELETE FROM core.metric_join_memory WHERE metric = ?",
            ps -> ps.setString(1, metric));
    }

    /**
     * Has the metric's next result reach the rows of every group, moved or not: those {@code entity}'s Processes judge
     * until then are judged without it (#2719). Each group is kept, so one the next result no longer has is reached too.
     */
    public static void reachAllAtNextResult(Connection c, long tenant, String entity, String metric) {
        String joiner = entity.toLowerCase(Locale.ROOT);
        lockMemory(c, tenant, joiner, metric);
        Jdbc.update(c, "MetricJoinWatch.reachAll", "UPDATE core.metric_join_group SET values_digest = ''::bytea WHERE "
            + "tenant_id = ? AND entity = ? AND metric = ?", ps -> bindJoin(ps, 1, tenant, joiner, metric));
    }

    private static void forgetGroups(Connection c, long tenant, String entity, String metric) {
        Jdbc.update(c, "MetricJoinWatch.forget", "DELETE FROM core.metric_join_group WHERE tenant_id = ? AND entity = ? "
            + "AND metric = ?", ps -> bindJoin(ps, 1, tenant, entity, metric));
    }

    private static void bindJoin(PreparedStatement ps, int first, long tenant, String entity, String metric)
        throws SQLException {
        ps.setLong(first, tenant);
        ps.setString(first + 1, entity);
        ps.setString(first + 2, metric);
    }
}

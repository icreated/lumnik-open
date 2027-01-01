package io.lumnik.hub.metric;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.MetricJoinSql;
import io.lumnik.hub.metric.MetricMutations.Digest;
import io.lumnik.hub.metric.MetricWatermark.Joined;
import io.lumnik.hub.metric.MetricWatermark.Reads;
import io.lumnik.hub.metric.MetricWatermark.Watermark;

import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;

/**
 * Whether a tenant's materialised metric owes a build (#2168): the one decision of the run hook, the sweep and the
 * recheck after a build (#2170). A run that changed none of the tables the metric reads only advances its current
 * generation: the runs it names, and its date when the sources now attest a newer one (#2343) — a run that saw nothing
 * new attests nothing and moves no date. A run that changed one, whatever its ending (Failed, Cancelled and reaped
 * included), owes a build. Eventually true: a Running run's committed chunks are left out of the digest until it ends,
 * and the decision is taken again then. #2349: a metric an Entity read joins is read the same way — a new result of it
 * owes a build, its result's date moving alone only advances the date. The sweep sees either at its next turn.
 */
public final class MetricFreshness {

    private MetricFreshness() {}

    /**
     * {@link #judge}'s answer. {@code ADVANCED}: the current generation names the live runs, its date what the sources
     * attest; no build is owed.
     */
    public enum Verdict { NOTHING, OWED, ADVANCED }

    /**
     * What the metric's tables say now: the newest landed run per table and the data's date, and the ended runs that
     * mutated them; the entity they were read for, whose coverage {@link #judge} walks for an {@code over_time}
     * generation only.
     */
    public record Live(Watermark watermark, Digest mutations, String entity) {}

    /**
     * {@link Live} for what {@code entity} reads, in {@code c}'s snapshot; empty when the tenant reads no such entity.
     * The one reading of both watermarks, for the judge here and for a build ({@code MetricMaterializer}).
     */
    public static Optional<Live> live(Connection c, long tenant, String entity) {
        return MetricWatermark.reads(c, tenant, entity).map(r -> {
            SortedMap<String, Joined> joined = joined(c, tenant, r);
            Watermark watermark = MetricWatermark.read(c, tenant, r.tables(), joined);
            return new Live(watermark, digest(r, joined, MetricMutations.counts(c, tenant, r.tables())), entity);
        });
    }

    /**
     * #2336: {@link Live#mutations} of each of {@code entities}, by entity, in {@code c}'s snapshot, built where
     * {@link #live} builds it ({@link #digest}) — the same tables ({@link MetricWatermark#reads}), the same joined
     * results ({@link #joined}), the same counts ({@link MetricMutations}) — for a reader that compares a result's
     * digest and dates nothing: no watermark. The counts of every table beneath them all in one statement. Empty for an
     * entity the tenant does not read.
     */
    public static Map<String, Optional<Digest>> digests(Connection c, long tenant, Collection<String> entities) {
        Map<String, Optional<Reads>> reads = new LinkedHashMap<>();
        for (String entity : entities) reads.computeIfAbsent(entity, e -> MetricWatermark.reads(c, tenant, e));
        Set<String> tables = new LinkedHashSet<>();
        reads.values().forEach(r -> r.ifPresent(read -> tables.addAll(read.tables())));
        Map<String, Long> counts = tables.isEmpty() ? Map.of() : MetricMutations.counts(c, tenant, tables);
        Map<String, Optional<Digest>> digests = new HashMap<>();
        reads.forEach((entity, r) -> digests.put(entity, r.map(read -> digest(read, joined(c, tenant, read), counts))));
        return digests;
    }

    /** The results of the metrics {@code r} joins (#2349), read once: {@link #live}'s watermark names them too. */
    private static SortedMap<String, Joined> joined(Connection c, long tenant, Reads r) {
        return MetricWatermark.joined(c, tenant, r.joined());
    }

    /**
     * The live digest of what {@code r} reads, the one place it is built: for {@link #live}, which the materialiser
     * compares, and for {@link #digests}, which Lux compares. Each of its tables' count, from {@code counts} (read over
     * them, or over more: {@link MetricMutations#counts}), and {@code joined}, its joined metrics' results
     * ({@link #joined}).
     */
    private static Digest digest(Reads r, SortedMap<String, Joined> joined, Map<String, Long> counts) {
        return MetricMutations.digest(counts, r.tables(), joined);
    }

    /**
     * Whether {@code now}, older than a result's date, is what {@code r} reads and not a stale reading (#2840): a source
     * of one file beneath it holds an older export, or the current result of a metric it joins is dated so, which only
     * the same step back does.
     */
    private static boolean steppedBack(Connection c, long tenant, Reads r, Instant now) {
        return MetricCoverage.steppedBack(c, tenant, r.tables())
            || joined(c, tenant, r).values().stream().anyMatch(j -> j != null && now.equals(j.asOf()));
    }

    /**
     * On the caller's admin transaction, in order: an obligation already pending, nothing (the build reads both in its
     * snapshot, and another path made the generation stale); no current generation at {@code definitionVersion}, or
     * one whose mutations are not {@code live}'s, owed; an {@code over_time} generation (#2248) whose sources' coverage
     * now has other participants, or has reached the instant it completes a new period, owed; one whose watermark is
     * not {@code live}'s, advanced; otherwise nothing. The
     * digests are compared as {@code jsonb}, never as Java trees, and a generation from before the ledger, its
     * mutations {@code NULL}, is owed; so is one that does not say what its Entity leaves out (#2720), and one over
     * another Entity's span whose watermark moved, or that an earlier version made (#2879). The advance moves the generation's {@code watermark} and {@code as_of} (with the
     * source holding it, #2400) only, in one statement guarded on it still being current with the mutations read, and
     * on its date never moving back, unless a source of one file stepped back to an older export (#2840):
     * when a newer generation won meanwhile, or {@code live} is older than what the generation already says (read
     * before another advance, or its newest writer is no longer live), it matches no row and the answer is nothing.
     */
    public static Verdict judge(Connection c, long tenant, String metric, int definitionVersion, Live live) {
        if (Jdbc.exists(c, "MetricFreshness.pending", "SELECT 1 FROM core.metric_refresh WHERE tenant_id = ? "
            + "AND metric = ?", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, metric);
            })) return Verdict.NOTHING;
        record Current(long id, int version, boolean sameMutations, boolean sameWatermark, String fingerprint,
                       Instant rebuildAt, boolean counted, Instant coverage, Instant asOf, boolean spanAsked) {}
        Optional<Current> current = Jdbc.queryOne(c, "MetricFreshness.current", "SELECT id, definition_version, "
            + "coalesce(mutations = ?::jsonb, false), watermark = ?::jsonb, coverage_fingerprint, coverage_rebuild_at, "
            + "left_out IS NOT NULL, coverage_as_of, as_of, span_asked IS NOT DISTINCT FROM md5(watermark::text) FROM core.metric_generation WHERE tenant_id = ? AND metric = ? AND current", ps -> {
                ps.setString(1, live.mutations().json());
                ps.setString(2, live.watermark().json());
                ps.setLong(3, tenant);
                ps.setString(4, metric);
            }, rs -> new Current(rs.getLong(1), rs.getInt(2), rs.getBoolean(3), rs.getBoolean(4), rs.getString(5),
                Jdbc.instant(rs, 6), rs.getBoolean(7), Jdbc.instant(rs, 8), Jdbc.instant(rs, 9), rs.getBoolean(10)));
        if (current.isEmpty() || current.get().version() != definitionVersion || !current.get().sameMutations()
            || !current.get().counted()) {
            return Verdict.OWED;
        }
        if (current.get().fingerprint() != null && MetricCoverage.owes(MetricCoverage.walk(c, tenant, live.entity()),
            current.get().fingerprint(), current.get().rebuildAt(), current.get().coverage())) return Verdict.OWED;
        if (!current.get().spanAsked()) {   // made, or its date moved alone, by an earlier version (V175)
            if (overAnothersSpan(c, tenant, live)) return Verdict.OWED;
            Jdbc.update(c, "MetricFreshness.spanAsked", "UPDATE core.metric_generation SET span_asked = md5(watermark::text) WHERE id = ? "
                + "AND tenant_id = ?", ps -> {
                    ps.setLong(1, current.get().id());
                    ps.setLong(2, tenant);
                });
        }
        Instant now = live.watermark().asOf();
        boolean back = now != null && current.get().asOf() != null && now.isBefore(current.get().asOf())
            && MetricWatermark.reads(c, tenant, live.entity()).filter(r -> steppedBack(c, tenant, r, now)).isPresent();
        // the same runs may date it back: a result from before the hub read a file's date so (V162), a source made one file
        if (current.get().sameWatermark() && !back) return Verdict.NOTHING;
        if (overAnothersSpan(c, tenant, live)) return Verdict.OWED;   // the date alone moves it
        int advanced = Jdbc.update(c, "MetricFreshness.advance", "UPDATE core.metric_generation SET watermark = ?::jsonb, "
            + "span_asked = md5((?::jsonb)::text), as_of = ?, as_of_held_by = ?::jsonb WHERE id = ? AND tenant_id = ? AND current AND mutations = ?::jsonb "
            + "AND (as_of IS NULL OR as_of <= ? OR ?)", ps -> {
                Timestamp asOf = now == null ? null : Timestamp.from(now);
                ps.setString(1, live.watermark().json());
                ps.setString(2, live.watermark().json());
                ps.setTimestamp(3, asOf);
                ps.setString(4, HeldByNames.stored(live.watermark().heldBy()));   // #2400: moves with the date
                ps.setLong(5, current.get().id());
                ps.setLong(6, tenant);   // the admin pool bypasses RLS: the statement names its tenant
                ps.setString(7, live.mutations().json());
                ps.setTimestamp(8, asOf); // never back: a NULL one moves only a generation with no date either
                ps.setBoolean(9, back);   // but with its file
            });
        return advanced == 1 ? Verdict.ADVANCED : Verdict.NOTHING;
    }

    /** #2879: whether an Entity beneath {@code live}'s reads another's span, by the manifests as they are parsed. */
    private static boolean overAnothersSpan(Connection c, long tenant, Live live) {
        return MetricWatermark.reads(c, tenant, live.entity())
            .filter(r -> r.entities().size() > 1 && MetricJoinSql.readsAnothersSpan(c, tenant, r.entities())).isPresent();
    }
}

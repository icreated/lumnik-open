package io.lumnik.hub.metric;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.metric.MetricCoverage.Coverage;
import io.lumnik.hub.metric.MetricMutations.Digest;
import io.lumnik.hub.metric.MetricWatermark.Watermark;

import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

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
            Watermark watermark = MetricWatermark.read(c, tenant, r.tables(), r.joined());
            return new Live(watermark, MetricMutations.read(c, tenant, r.tables(), watermark.joined()), entity);
        });
    }

    /**
     * On the caller's admin transaction, in order: an obligation already pending, nothing (the build reads both in its
     * snapshot, and another path made the generation stale); no current generation at {@code definitionVersion}, or
     * one whose mutations are not {@code live}'s, owed; an {@code over_time} generation (#2248) whose sources' coverage
     * now has other participants, or has reached the instant it completes a new period, owed; one whose watermark is
     * not {@code live}'s, advanced; otherwise nothing. The
     * digests are compared as {@code jsonb}, never as Java trees, and a generation from before the ledger, its
     * mutations {@code NULL}, is owed. The advance moves the generation's {@code watermark} and {@code as_of} only, in
     * one statement guarded on it still being current with the mutations read, and on its date never moving back:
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
                       Instant rebuildAt) {}
        Optional<Current> current = Jdbc.queryOne(c, "MetricFreshness.current", "SELECT id, definition_version, "
            + "coalesce(mutations = ?::jsonb, false), watermark = ?::jsonb, coverage_fingerprint, coverage_rebuild_at "
            + "FROM core.metric_generation WHERE tenant_id = ? AND metric = ? AND current", ps -> {
                ps.setString(1, live.mutations().json());
                ps.setString(2, live.watermark().json());
                ps.setLong(3, tenant);
                ps.setString(4, metric);
            }, rs -> new Current(rs.getLong(1), rs.getInt(2), rs.getBoolean(3), rs.getBoolean(4), rs.getString(5),
                Jdbc.instant(rs, 6)));
        if (current.isEmpty() || current.get().version() != definitionVersion || !current.get().sameMutations()) {
            return Verdict.OWED;
        }
        if (current.get().fingerprint() != null) {
            Coverage now = MetricCoverage.walk(c, tenant, live.entity());
            if (!now.fingerprint().equals(current.get().fingerprint())) return Verdict.OWED;
            Instant rebuildAt = current.get().rebuildAt();
            if (now.asOf() != null && (rebuildAt == null || !now.asOf().isBefore(rebuildAt))) return Verdict.OWED;
        }
        if (current.get().sameWatermark()) return Verdict.NOTHING;
        int advanced = Jdbc.update(c, "MetricFreshness.advance", "UPDATE core.metric_generation SET watermark = ?::jsonb, "
            + "as_of = ? WHERE id = ? AND tenant_id = ? AND current AND mutations = ?::jsonb "
            + "AND (as_of IS NULL OR as_of <= ?)", ps -> {
                Timestamp asOf = live.watermark().asOf() == null ? null : Timestamp.from(live.watermark().asOf());
                ps.setString(1, live.watermark().json());
                ps.setTimestamp(2, asOf);
                ps.setLong(3, current.get().id());
                ps.setLong(4, tenant);   // the admin pool bypasses RLS: the statement names its tenant
                ps.setString(5, live.mutations().json());
                ps.setTimestamp(6, asOf); // never back: a NULL one moves only a generation with no date either
            });
        return advanced == 1 ? Verdict.ADVANCED : Verdict.NOTHING;
    }
}

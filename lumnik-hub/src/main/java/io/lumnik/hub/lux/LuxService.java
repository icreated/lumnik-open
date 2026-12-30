package io.lumnik.hub.lux;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.lux.AttestationPaths.Bounded;
import io.lumnik.hub.lux.LuxAnswer.Business;
import io.lumnik.hub.lux.LuxAnswer.EvaluatedOn;
import io.lumnik.hub.lux.LuxAnswer.Policy;
import io.lumnik.hub.lux.LuxAnswer.Reason;
import io.lumnik.hub.lux.LuxAnswer.RuleVerdict;
import io.lumnik.hub.lux.LuxAnswer.Trust;
import io.lumnik.hub.lux.LuxTrustReader.MetricTarget;
import io.lumnik.hub.lux.LuxTrustReader.TrustRead;
import io.lumnik.hub.lux.VitalStore.StoredVital;
import io.lumnik.hub.metric.Availability;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricReader;
import io.lumnik.hub.metric.MetricReader.MetricRows;
import io.lumnik.hub.metric.MetricStore;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.scheduler.TenantScope;
import io.lumnik.hub.unit.UnitsStore;
import io.quarkus.agroal.DataSource;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Lux's answer (#2336): each vital the caller may read ({@link VitalStore#visible}), its business verdict and its trust
 * verdict. The vitals and their metrics are found in two statements ({@link #found}). Each vital's fitness is judged on
 * every read, each metric's manifest parsed once: a metric gone, invalid, owned where the rule's owner does not read
 * it, or no longer fit ({@link VitalFit}), and a vital this hub no longer reads ({@link StoredVital#valid}), is
 * {@code policy.invalid}, and nothing is read for it. Per metric, whatever the number of its vitals: one business read
 * through {@link MetricReader} (the readonly pool, the tenant's RLS), which names the result G; the metrics' reads side
 * by side ({@link #reads}). Then one {@code REPEATABLE READ} transaction on
 * admin for the whole answer, none when no rule is shown: every trust read, of each G by its id, the metrics together
 * ({@link LuxTrustReader#readAll}), and every visibility lookup ({@link LuxVisibility}). A read that fails is an
 * {@code evaluation.error}, logged with its component, its text never in the answer; the other floor is still read and
 * shown. Nothing is written.
 */
@ApplicationScoped
public class LuxService {

    private static final Logger LOG = Logger.getLogger(LuxService.class);

    /** A vital reads one row; read up to two, a second says the result is not one row. */
    private static final int CAP = 2;

    @Inject VitalStore vitals;
    @Inject MetricStore metrics;
    @Inject MetricReader reader;
    @Inject LuxTrustReader trust;
    @Inject EntityRegistry entities;
    @Inject UnitsStore units;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    /** The pool {@link MetricReader} reads on: its size bounds {@link #readers}, nothing here reads on it. */
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;

    /** Half the readonly pool: the business reads every Lux answer of the hub holds at once, at most. */
    private Semaphore readers;

    /** Each metric's manifest, parsed once per stored text whatever the number of answers that judge it. */
    private final ParsedManifests<Optional<MetricManifest>> manifests = new ParsedManifests<>(VitalFit::readable);

    @PostConstruct
    void bound() {
        readers = new Semaphore(Math.max(1, readonlyDs.getConfiguration().connectionPoolConfiguration().maxSize() / 2));
    }

    /** The vitals of an answer, as the tenant reads them, and their metrics by name: a name gone is absent. */
    public record Found(List<StoredVital> vitals, Map<String, StoredMetric> metrics) {

        public Optional<StoredMetric> metricOf(StoredVital v) {
            return Optional.ofNullable(metrics.get(v.metric()));
        }

        /** Those whose metric, empty when gone, {@code keep} accepts. */
        Found where(Predicate<Optional<StoredMetric>> keep) {
            return new Found(vitals.stream().filter(v -> keep.test(metricOf(v))).toList(), metrics);
        }
    }

    /** A vital the caller may read, its metric as found ({@code metric} empty when gone), and whether it fits it. */
    private record Shown(StoredVital vital, Optional<StoredMetric> metric, boolean fit) {

        String metricName() {
            return vital.metric();
        }
    }

    /**
     * What one metric's business read gave: G, the result its rows came from (null when the read failed), the version
     * they were computed at, its rows — or {@code code}, the reason code that stands for them all.
     */
    private record Read(Availability g, int definitionVersion, List<Map<String, Object>> rows, String code) {

        static Read failed() {
            return new Read(null, 0, List.of(), ReasonCodes.EVALUATION_ERROR);
        }

        /** The verdict of {@code vital} on this result. */
        BusinessVerdict verdict(VitalManifest vital) {
            if (code != null) return unknown(code);
            if (rows.isEmpty()) return unknown(ReasonCodes.VALUE_UNKNOWN);
            if (!rows.get(0).containsKey(vital.measure())) return unknown(ReasonCodes.EVALUATION_ERROR);
            return VitalEvaluator.business(vital, rows.get(0).get(vital.measure()));
        }

        /** The result judged; null when none was read. */
        EvaluatedOn evaluatedOn() {
            return g == null || g.generation() == null ? null
                : new EvaluatedOn(g.generation(), definitionVersion, g.computedAt());
        }
    }

    /**
     * Every vital of {@code tenant} (or the one named) and its metric, as the tenant reads them: two statements, the
     * metrics in one whatever their number. Nothing is judged yet: {@link #answer(long, Found)} keeps what the caller
     * may read.
     */
    public Found found(long tenant, Optional<String> name) {
        List<StoredVital> stored = name.map(n -> vitals.find(tenant, n).stream().toList())
            .orElseGet(() -> vitals.list(tenant));
        Set<String> names = stored.stream().map(StoredVital::metric).collect(Collectors.toSet());
        return new Found(stored, names.isEmpty() ? Map.of() : metrics.findAll(tenant, names));
    }

    /** The title of the metric each vital of {@code found} judges, by vital name; none when it has none to read. */
    Map<String, String> titles(Found found) {
        Map<String, String> titles = new HashMap<>();
        for (StoredVital v : found.vitals()) {
            found.metricOf(v).flatMap(m -> manifests.of(m.name(), m.yaml())).map(MetricManifest::title)
                .ifPresent(title -> titles.put(v.name(), title));
        }
        return titles;
    }

    /** Every vital of {@code tenant} the caller may read, or the one named, in name order. */
    public LuxAnswer answer(long tenant, Optional<String> name) {
        return answer(tenant, found(tenant, name));
    }

    /** The verdicts of the vitals {@code found} the caller may read, in name order. */
    public LuxAnswer answer(long tenant, Found found) {
        Map<String, Optional<StoredMetric>> known = new HashMap<>();
        Map<Long, Vocabulary> unitsOf = new HashMap<>();   // each vital's owner's (#2541), read once
        List<Shown> shown = new ArrayList<>();
        for (StoredVital v : found.vitals()) {
            Optional<StoredMetric> m = found.metricOf(v);
            if (!VitalStore.visible(m)) continue;
            known.put(v.metric(), m);
            boolean fit = v.valid() && m.isPresent() && VitalFit.unfit(m.get(), v.owner(),
                manifests.of(m.get().name(), m.get().yaml()), v.manifest().measure(), v.manifest().unit(),
                v.measureUnit(), unitsOf.computeIfAbsent(v.owner(), units::vocabulary))
                .isEmpty();
            shown.add(new Shown(v, m, fit));
        }
        if (shown.isEmpty()) return new LuxAnswer(Instant.now(), List.of());

        Map<String, Read> reads = reads(tenant, shown);

        List<RuleVerdict> rules = Jdbc.transaction(adminDs, "LuxService.trust", c -> {
            Jdbc.repeatableRead(c);
            Map<String, TrustRead> trusts = trusts(c, tenant, shown, reads);
            LuxVisibility visibility = new LuxVisibility(c, tenant, metrics, entities, known);
            // every lookup of the answer at once: each rule's reasons then find theirs read
            visibility.read(trusts.values().stream().flatMap(t -> Stream.concat(
                t.reasons().stream().filter(r -> r.state() != TrustState.ATTESTED), t.accepted().stream())).toList());
            List<RuleVerdict> out = new ArrayList<>();
            for (Shown s : shown) {
                out.add(verdict(s, reads.get(s.metricName()), trusts.get(s.metricName()), visibility));
            }
            return out;
        });
        return new LuxAnswer(Instant.now(), rules);
    }

    /**
     * The business read of each metric {@code shown} that fits, by name, each its own ({@link #read}), side by side on
     * virtual threads: at most half the readonly pool's connections held by every Lux answer of the hub together
     * ({@link #readers}), the other half left to the views, exports and checks that share it. A read holds one readonly
     * connection, then, committed, one of admin for its obligation, never both at once, and nothing waits for a permit
     * or a read while holding a connection: the answer's admin transaction opens after every read has ended.
     */
    private Map<String, Read> reads(long tenant, List<Shown> shown) {
        Map<String, StoredMetric> fit = new LinkedHashMap<>();
        for (Shown s : shown) {
            if (s.fit()) fit.putIfAbsent(s.metricName(), s.metric().get());
        }
        Map<String, Future<Read>> pending = new LinkedHashMap<>();
        try (ExecutorService side = Executors.newVirtualThreadPerTaskExecutor()) {
            fit.forEach((name, m) -> pending.put(name, side.submit(() -> readAside(tenant, m))));
            Map<String, Read> reads = new HashMap<>();
            pending.forEach((name, f) -> reads.put(name, join(f)));
            return reads;
        }
    }

    /**
     * {@link #read} of {@code m} on a worker thread, holding a permit of {@link #readers}, under its tenant as a request
     * runs ({@link TenantScope}: the tenant's id — never the system mode — for the Hibernate filter, for the RLS binding
     * of the default pool, and in the log's MDC, so a failed read's WARN names it), all three as they were once it ends.
     */
    private Read readAside(long tenant, StoredMetric m) throws InterruptedException {
        readers.acquire();
        try {
            return TenantScope.get(tenant, () -> read(tenant, m));
        } finally {
            readers.release();
        }
    }

    /**
     * A read's {@link Read}. {@link #read} answers its own failures ({@code evaluation.error}): what leaves here is an
     * {@link Error}, as itself, or a wait interrupted.
     */
    private static Read join(Future<Read> read) {
        try {
            return read.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while reading the metrics", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Error error) throw error;
            throw new IllegalStateException("a metric's read failed", e.getCause());
        }
    }

    /** The one business read of {@code m}: its first rows, at most {@link #CAP}, and the result they came from. */
    private Read read(long tenant, StoredMetric m) {
        String component = "metric:" + m.name();
        MetricRows rows;
        try {
            rows = reader.read(tenant, m.name(), CAP, Optional.empty());
        } catch (RuntimeException e) {   // its budget spent, its version moved, its view gone under the read
            LuxLog.failure(LOG, component, "the business read failed", e);
            return Read.failed();
        }
        if (rows.definitionVersion() != m.definitionVersion() || rows.materialized().isEmpty()) {
            LOG.warnf("lux: %s on %s: the metric changed between its fitness and its read",
                ReasonCodes.EVALUATION_ERROR, component);
            return Read.failed();
        }
        Availability g = rows.materialized().get();
        if (g.computing()) return new Read(g, rows.definitionVersion(), List.of(), ReasonCodes.RESULT_NONE);
        if (rows.rows().size() > 1) {
            LOG.warnf("lux: %s on %s: the result is not one row", ReasonCodes.EVALUATION_ERROR, component);
            return new Read(g, rows.definitionVersion(), List.of(), ReasonCodes.EVALUATION_ERROR);
        }
        return new Read(g, rows.definitionVersion(), rows.rows(), null);
    }

    /**
     * The trust of each metric {@code shown}, by name: of the result its read judged — of none when nothing was read:
     * the streams beneath still count — every metric found read together ({@link LuxTrustReader#readAll}). A metric
     * gone leaves nothing to read beneath it. A stored digest the hub cannot read is the reader's to say, beside
     * everything it judged beneath.
     */
    private Map<String, TrustRead> trusts(Connection c, long tenant, List<Shown> shown, Map<String, Read> reads) {
        Map<String, TrustRead> trusts = new HashMap<>();
        Map<String, MetricTarget> targets = new LinkedHashMap<>();
        for (Shown s : shown) {
            String metric = s.metricName();
            if (s.metric().isEmpty()) {
                trusts.put(metric, new TrustRead(TrustState.UNKNOWN, null, List.of(TrustReason.on(
                    ReasonCodes.ATTESTATION_NONE, TrustState.UNKNOWN, List.of("metric:" + metric))), List.of()));
                continue;
            }
            Read read = reads.get(metric);
            targets.computeIfAbsent(metric, m -> MetricTarget.of(m, s.metric().get().entity(),
                read == null ? null : read.g()));
        }
        trusts.putAll(trust.readAll(c, tenant, targets.values()));
        return trusts;
    }

    /** One rule's two verdicts; {@code read} is its metric's, null when no vital fits it. */
    private RuleVerdict verdict(Shown s, Read read, TrustRead t, LuxVisibility visibility) {
        VitalManifest vital = s.vital().manifest();
        String id = "vital:" + s.vital().name();
        BusinessVerdict b = s.fit() ? read.verdict(vital) : unknown(ReasonCodes.POLICY_INVALID);
        if (s.fit() && read.code() == null && ReasonCodes.EVALUATION_ERROR.equals(b.reason())) {
            LOG.warnf("lux: %s on %s: its measure is not a number of the result", ReasonCodes.EVALUATION_ERROR, id);
        }
        // narrowed to what the caller may know first: the order and the cut never read a hidden name; a healthy
        // reason is never shown, so never prefixed
        Bounded told = visibility.bound(t.reasons().stream().filter(r -> r.state() != TrustState.ATTESTED)
            .map(r -> under(id, r)).toList());
        List<Reason> reasons = told.shown().stream().map(Reason::of).toList();
        List<Reason> accepted = visibility.told(t.accepted().stream().map(r -> under(id, r)).toList()).stream()
            .map(Reason::of).toList();
        Policy policy = new Policy(s.vital().name(), s.vital().revision(), s.vital().appliedAt(),
            s.vital().valid() ? vital.owner() : null);
        return new RuleVerdict(id, "metric:" + s.metricName(),
            new Business(b.state().wire(), b.reason(), policy, s.fit() ? read.evaluatedOn() : null),
            new Trust(t.state().wire(), t.attestedUntil(), reasons, told.omitted(), accepted),
            TrustRules.confirmed(b.state(), t.state()));
    }

    /** {@code r} with its path starting at the vital. */
    private static TrustReason under(String vital, TrustReason r) {
        List<String> path = new ArrayList<>(r.path().size() + 1);
        path.add(vital);
        path.addAll(r.path());
        return new TrustReason(r.code(), r.state(), r.component(), r.writer(), r.since(), r.zone(), r.judgedAt(),
            List.copyOf(path), r.column(), r.count(), r.holds(), r.held());
    }

    private static BusinessVerdict unknown(String reason) {
        return new BusinessVerdict(BusinessState.UNKNOWN, reason);
    }
}

package io.lumnik.hub.period;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.period.CloseSnapshot.Source;
import io.lumnik.hub.period.CloseSnapshot.Subject;
import io.lumnik.hub.period.CloseSnapshot.Tier;
import io.lumnik.hub.sql.TenantRlsScope;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Closed periods (#2302), as {@code core.close_snapshot} keeps them: written whole once, never changed. Every statement
 * runs as {@code lumnik_app} (the default datasource) under the tenant's RLS, so the immutability V126 grants is the
 * one this store meets: it can insert and read, nothing else. The {@code replaces} rules are the constraints'
 * (a close replaced once, the target existing); the store adds the scope a correction keeps.
 */
@ApplicationScoped
public class CloseSnapshotStore {

    private static final TypeReference<List<Map<String, Object>>> LIST = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final TypeReference<Map<String, String>> MEMBERSHIP = new TypeReference<>() {};

    private static final String HEADER = "name, scope, source::text, tiers::text, default_tier, metrics::text, "
        + "freshness::text, closed_at, closed_by, replaces, subjects, "
        + "(SELECT r.name FROM core.close_snapshot r WHERE r.tenant_id = s.tenant_id AND r.replaces = s.name)";

    /**
     * Why a close was not written, with the status a door answers. {@code targetScope} is the scope of the close a
     * correction named, when the refusal is about it: a door answers {@code 404} to a caller who does not hold it, so
     * another scope's close is not shown to exist. Null otherwise.
     */
    public static final class Refused extends RuntimeException {
        private final int status;
        private final String targetScope;

        Refused(int status, String reason) {
            this(status, reason, null);
        }

        Refused(int status, String reason, String targetScope) {
            super(reason);
            this.status = status;
            this.targetScope = targetScope;
        }

        public int status() {
            return status;
        }

        public String targetScope() {
            return targetScope;
        }
    }

    @Inject AgroalDataSource ds;   // lumnik_app: SELECT and INSERT only on the close tables (V126)
    @Inject ObjectMapper mapper;

    /** Numbers read back with every digit the close wrote: 5090.00 stays 5090.00. */
    private ObjectMapper reader;

    @PostConstruct
    void init() {
        reader = mapper.copy().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    /**
     * Writes {@code close} whole, in one transaction: its header, then its subjects in order. {@code replacedBy} is not
     * stored (it is the successor's {@code replaces}), nor {@code subjectCount} (the subjects are counted). Refused,
     * nothing written: an existing name ({@code 409}); a {@code replaces} this tenant does not hold ({@code 404}),
     * already replaced ({@code 409}), or of another scope ({@code 409}, carrying the target's scope).
     */
    public void insert(long tenant, CloseSnapshot close) {
        try {
            Jdbc.transaction(ds, "CloseSnapshotStore.insert", c -> {
                TenantRlsScope.applyToOwnTransaction(c, tenant);
                insert(c, tenant, close);
                return null;
            });
        } catch (RuntimeException e) {
            throw refusal(e, tenant, close.name(), close.replaces()).orElseThrow(() -> e);
        }
    }

    /**
     * {@link #insert(long, CloseSnapshot)} on a transaction the caller holds, the tenant's RLS already applied: a capture
     * writes its close in the snapshot it read (#2302). A constraint lost there fails the caller's transaction; the
     * caller maps it with {@link #refusal} once that transaction is over.
     */
    void insert(Connection c, long tenant, CloseSnapshot close) throws SQLException {
        if (close.replaces() != null) requireReplaceable(c, tenant, close);
        insertHeader(c, tenant, close);
        insertSubjects(c, tenant, close);
    }

    /** The close a correction names: its scope, and the close that already replaced it (null: none). */
    private record Target(String scope, String replacedBy) {}

    /** The target exists for this tenant, has no successor yet, and is of the same scope. */
    private static void requireReplaceable(Connection c, long tenant, CloseSnapshot close) {
        Optional<Target> found = Jdbc.queryOne(c, "CloseSnapshotStore.target", "SELECT s.scope, (SELECT r.name FROM "
                + "core.close_snapshot r WHERE r.tenant_id = s.tenant_id AND r.replaces = s.name) "
                + "FROM core.close_snapshot s WHERE s.tenant_id = ? AND s.name = ?",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, close.replaces());
            }, rs -> new Target(rs.getString(1), rs.getString(2)));
        if (found.isEmpty()) throw new Refused(404, "no period " + close.replaces());
        Target target = found.get();
        // the scope first, carried on every refusal about the target: a door hides a close its caller may not read
        if (!target.scope().equals(close.scope()))
            throw new Refused(409, "a correction keeps the scope of the period it replaces", target.scope());
        if (target.replacedBy() != null)
            throw new Refused(409, "period " + close.replaces() + " was already replaced by " + target.replacedBy(),
                target.scope());
    }

    private void insertHeader(Connection c, long tenant, CloseSnapshot close) {
        Jdbc.update(c, "CloseSnapshotStore.header", "INSERT INTO core.close_snapshot (tenant_id, name, scope, source, "
            + "tiers, default_tier, metrics, freshness, closed_at, closed_by, replaces, subjects) "
            + "VALUES (?, ?, ?, ?::jsonb, ?::jsonb, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?)", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, close.name());
                ps.setString(3, close.scope());
                ps.setString(4, json(stored(close.source())));
                ps.setString(5, json(close.tiers().stream().map(CloseSnapshotStore::stored).toList()));
                ps.setString(6, close.defaultTier());
                ps.setString(7, json(close.metrics()));
                ps.setString(8, json(close.freshness()));
                ps.setTimestamp(9, Timestamp.from(close.closedAt()));
                if (close.closedBy() == null) ps.setNull(10, Types.BIGINT); else ps.setLong(10, close.closedBy());
                ps.setString(11, close.replaces());
                ps.setInt(12, close.subjects().size());
            });
    }

    /** A source's stored form: its own keys, never a Java name, so that no rename moves what is kept forever. */
    private static Map<String, Object> stored(Source source) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", source.kind());
        m.put("name", source.name());
        return m;
    }

    /** A tier's stored form, as {@link #stored(Source)}. */
    private static Map<String, Object> stored(Tier tier) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", tier.name());
        m.put("process", tier.process());
        m.put("process_revision", tier.processRevision());
        return m;
    }

    /** Subjects sent this many at a time: tens of thousands are never held as one batch. */
    private static final int BATCH = 1000;

    /** Batches of {@link #BATCH}, in the close's one transaction: written whole or not at all. */
    private void insertSubjects(Connection c, long tenant, CloseSnapshot close) throws SQLException {
        if (close.subjects().isEmpty()) return;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO core.close_snapshot_subject (tenant_id, name, "
            + "ordinal, subject, tier, membership, \"values\") VALUES (?, ?, ?, ?::jsonb, ?, ?::jsonb, ?::jsonb)")) {
            int ordinal = 0;
            for (Subject s : close.subjects()) {
                ps.setLong(1, tenant);
                ps.setString(2, close.name());
                ps.setInt(3, ordinal++);
                ps.setString(4, json(s.subject()));
                ps.setString(5, s.tier());
                ps.setString(6, json(s.membership()));
                ps.setString(7, json(s.values()));
                ps.addBatch();
                if (ordinal % BATCH == 0) ps.executeBatch();
            }
            if (ordinal % BATCH != 0) ps.executeBatch();
        }
    }

    /**
     * A unique constraint a concurrent close won, as the refusal the checks would have said, read again in two small
     * statements, never from the driver's text: the name taken, else the target replaced meanwhile, and by which. A
     * failure of that read keeps the constraint's as its cause.
     */
    Optional<Refused> refusal(RuntimeException e, long tenant, String name, String replaces) {
        if (e instanceof Refused r) return Optional.of(r);
        if (!"23505".equals(Jdbc.sqlStateOf(e))) return Optional.empty();
        try {
            return Optional.of(Jdbc.transaction(ds, "CloseSnapshotStore.refusal", c -> {
                TenantRlsScope.applyToOwnTransaction(c, tenant);
                boolean taken = Jdbc.exists(c, "CloseSnapshotStore.refusal name", "SELECT 1 FROM core.close_snapshot "
                    + "WHERE tenant_id = ? AND name = ?", ps -> {
                        ps.setLong(1, tenant);
                        ps.setString(2, name);
                    });
                if (taken || replaces == null) return new Refused(409, "period " + name + " exists");
                Optional<String> by = Jdbc.queryOne(c, "CloseSnapshotStore.refusal successor", "SELECT name FROM "
                    + "core.close_snapshot WHERE tenant_id = ? AND replaces = ?", ps -> {
                        ps.setLong(1, tenant);
                        ps.setString(2, replaces);
                    }, rs -> rs.getString(1));
                Optional<String> scope = Jdbc.queryOne(c, "CloseSnapshotStore.refusal target", "SELECT scope FROM "
                    + "core.close_snapshot WHERE tenant_id = ? AND name = ?", ps -> {
                        ps.setLong(1, tenant);
                        ps.setString(2, replaces);
                    }, rs -> rs.getString(1));
                return new Refused(409, "period " + replaces + " was already replaced"
                    + by.map(x -> " by " + x).orElse(""), scope.orElse(null));
            }));
        } catch (RuntimeException read) {
            read.addSuppressed(e);
            throw read;
        }
    }

    /** One close of this tenant, with its subjects in order and the close that replaced it; empty when none. */
    public Optional<CloseSnapshot> find(long tenant, String name) {
        if (name == null || !CloseSnapshot.NAME.matcher(name).matches()) return Optional.empty();
        return Jdbc.transaction(ds, "CloseSnapshotStore.find", c -> {
            TenantRlsScope.applyToOwnTransaction(c, tenant);
            Optional<CloseSnapshot> header = Jdbc.queryOne(c, "CloseSnapshotStore.find header", "SELECT " + HEADER
                + " FROM core.close_snapshot s WHERE s.tenant_id = ? AND s.name = ?", ps -> {
                    ps.setLong(1, tenant);
                    ps.setString(2, name);
                }, this::header);
            if (header.isEmpty()) return Optional.<CloseSnapshot>empty();
            List<Subject> subjects = Jdbc.query(c, "CloseSnapshotStore.find subjects", "SELECT subject::text, tier, "
                + "membership::text, \"values\"::text FROM core.close_snapshot_subject WHERE tenant_id = ? AND name = ? "
                + "ORDER BY ordinal", ps -> {
                    ps.setLong(1, tenant);
                    ps.setString(2, name);
                }, rs -> new Subject(read(rs.getString(1), MAP), rs.getString(2), read(rs.getString(3), MEMBERSHIP),
                    read(rs.getString(4), LIST)));
            return Optional.of(header.get().withSubjects(subjects));
        });
    }

    /** This tenant's closes, newest first, without their subjects. */
    public List<CloseSnapshot> list(long tenant) {
        return Jdbc.transaction(ds, "CloseSnapshotStore.list", c -> {
            TenantRlsScope.applyToOwnTransaction(c, tenant);
            return Jdbc.query(c, "CloseSnapshotStore.list", "SELECT " + HEADER + " FROM core.close_snapshot s "
                + "WHERE s.tenant_id = ? ORDER BY s.closed_at DESC, s.name", ps -> ps.setLong(1, tenant),
                this::header);
        });
    }

    /** A close's header as stored, its subjects not read. */
    private CloseSnapshot header(ResultSet rs) throws SQLException {
        Map<String, Object> source = read(rs.getString(3), MAP);
        List<Tier> tiers = read(rs.getString(4), LIST).stream().map(t -> new Tier(text(t, "name"), text(t, "process"),
            t.get("process_revision") instanceof Number n ? Long.valueOf(n.longValue()) : null)).toList();
        return new CloseSnapshot(rs.getString(1), rs.getString(2), new Source(text(source, "kind"), text(source, "name")),
            tiers, rs.getString(5), read(rs.getString(6), LIST), read(rs.getString(7), LIST),
            Jdbc.instant(rs, 8), rs.getObject(9, Long.class), rs.getString(10), rs.getString(12), rs.getInt(11),
            List.of());
    }

    /** A stored text read by its own key; absent, null. */
    private static String text(Map<String, Object> m, String key) {
        return m.get(key) instanceof String v ? v : null;
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a period's " + value.getClass().getSimpleName() + " did not write as JSON", e);
        }
    }

    private <T> T read(String json, TypeReference<T> type) {
        try {
            return reader.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a stored period did not read back", e);
        }
    }
}

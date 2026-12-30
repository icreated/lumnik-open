package io.lumnik.hub.process;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.search.mark.MatchKeyEncoding;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.lumnik.hub.sql.TemporalText;
import io.lumnik.hub.sql.TenantRlsScope;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.postgresql.PGStatement;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteTable;

/**
 * The fused row a change in a source table belongs to (#1833): which row it is, then its content.
 *
 * <p><b>Two datasources, on purpose.</b> The key of the changed source row is derived on {@code admin}, with the tenant
 * bound in the predicate — the same way the consumer reads the source row itself. The fused row is read on
 * {@code readonly} under {@link TenantRlsScope}: the Entity view is {@code security_invoker} and carries no
 * {@code tenant_id}, so the tenant's isolation is the RLS of the tables under it. Read as {@code admin}, another tenant's
 * rows holding the same key would be fused into this one's.
 */
@ApplicationScoped
class FusedRowReader {

    private static final ObjectMapper JSON = Mappers.reading().build();

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;

    /** The Entity's catalog facts (history tables, column types) — what the key expressions are built from. */
    EntityViewCompiler.Sources catalog(EntityManifest m) {
        // a block, not an expression: Jdbc.transaction has a void overload the expression would match too
        return Jdbc.transaction(adminDs, "FusedRowReader.catalog", c -> { return EntityViewCompiler.sources(c, m); });
    }

    /** An Entity's view and the columns it is read by: its {@code match:} columns, and the types the view gives them. */
    record FusedView(String view, List<String> matchColumns, List<String> matchTypes) {}

    /**
     * The match tuple of the fused row the source row of {@code row} belongs to, as the view casts it to text; empty when the
     * row belongs to none — a match column that is no key ({@link EntityViewCompiler#keyed}) puts it outside the view.
     *
     * @param keyExprs {@link EntityViewCompiler#matchKeyExpressions} of the event's table
     * @param rowId the hybrid row's id, {@code null} for a dynamic table
     *
     * <p>A row that left its table ({@link RowEventGate#ROW_LEFT}) is read off what its event carries: the columns the key is
     * made of, in a row of the table's own types.
     */
    Optional<FusedKey> key(EventOutboxRow row, List<String> keyExprs, String hashColumn, Long rowId) {
        StringBuilder select = new StringBuilder("SELECT ");
        for (int i = 0; i < keyExprs.size(); i++) select.append(i == 0 ? "" : ", ").append(keyExprs.get(i)).append("::text");
        boolean left = RowEventGate.ROW_LEFT.equals(row.getEventType());
        String sql = select + " FROM " + (left ? "jsonb_populate_record(NULL::" + quoteTable(row.getEntity())
            + ", ?::jsonb)"
            : quoteTable(row.getEntity()) + SourceRows.where(hashColumn));
        Jdbc.Binder binder = !left ? SourceRows.binder(rowId, row.getTenantId(), row.getEntityKey())
            : ps -> ps.setString(1, json(row.getCarried()));
        // a key's text in UTC, as the view casts it (#1325)
        Optional<List<String>> values = Jdbc.transaction(adminDs, "FusedRowReader.key", c -> {
            TemporalText.utcSession(c);
            return Jdbc.queryOne(c, "FusedRowReader.key", sql,
                binder, rs -> {
                    List<String> cells = new ArrayList<>();
                    for (int i = 1; i <= keyExprs.size(); i++) cells.add(rs.getString(i));
                    return cells;
                });
        });
        return values.filter(v -> v.stream().allMatch(EntityViewCompiler::isKey)).map(FusedKey::new);
    }

    private static String json(Map<String, String> carried) {
        try {
            return JSON.writeValueAsString(carried);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("an event's key did not serialize", e);
        }
    }

    /** A fused row's match tuple, as text; {@link #canonical} is the view's {@code _canonical_key}. */
    record FusedKey(List<String> values) {
        String canonical() { return MatchKeyEncoding.encode(values); }
    }

    /**
     * The read: by the match columns, not by {@code _canonical_key}. The key is an expression of them, so a filter on
     * it reaches each source as a filter on an expression — a sequential scan of every source per event (measured:
     * 99,999 rows removed per source at 100,000 rows). A plain match column is pushed below the view's
     * {@code GROUP BY} into each source, and uses an index on it where there is one ({@code FusedReadPlanIT}).
     * The value is bound as text and cast to the column's type, so the column itself stays uncast.
     */
    static String readSql(FusedView v) {
        return "SELECT * FROM " + quoteTable(v.view()) + " WHERE " + keyPredicate(v, "", i -> "?::" + v.matchTypes().get(i));
    }

    /**
     * The view's match columns bound to a value each: {@code qualifier.column = <rhs(i)>}, all of them. The one way a read
     * puts keys into the view, whether a single key ({@link #readSql}) or a page's ({@link #pageSql}): a plain column
     * compared, which PostgreSQL pushes below the view's {@code GROUP BY} into each source.
     */
    private static String keyPredicate(FusedView v, String qualifier, IntFunction<String> rhs) {
        return IntStream.range(0, v.matchColumns().size())
            .mapToObj(i -> qualifier + quoteIdent(v.matchColumns().get(i)) + " = " + rhs.apply(i))
            .collect(Collectors.joining(" AND "));
    }

    /**
     * The fused rows of {@code subjects} (each a match key) — a batch of held subjects — read under {@code tenantId}'s
     * RLS: by subject digest, a subject the view has no row for absent — one of another match key too. One connection and one statement shape: each key
     * is the single-key read the plan checks cover ({@code FusedReadPlanIT}), never an {@code ANY(?)} the view could not
     * push down. In a transaction of its own: the caller's is on {@code admin}, and a second non-XA connection cannot
     * join it.
     */
    Map<String, Map<String, Object>> readAll(FusedView v, List<RowSubject> subjects, long tenantId) {
        return QuarkusTransaction.requiringNew().call(() -> {
            Map<String, Map<String, Object>> out = new HashMap<>();
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, tenantId);
                // one statement for the batch: the same SQL shape, a different key each time
                try (PreparedStatement ps = c.prepareStatement(readSql(v))) {
                    // never a server-named statement: a generic plan would not see the bound key (#966)
                    ps.unwrap(PGStatement.class).setPrepareThreshold(0);
                    for (RowSubject s : subjects) {
                        List<String> values = s.fusedKey().orElseThrow().values();
                        // a subject kept under another match key (the Entity applied again since) is no row of the view
                        if (values.size() != v.matchColumns().size()) continue;
                        for (int i = 0; i < values.size(); i++) ps.setString(i + 1, values.get(i));
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) out.put(s.digest(), SourceRows.toMap(rs));
                        }
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException(Jdbc.failureText("FusedRowReader.readAll", e), e);
            }
            return out;
        });
    }

    /** The view's rows as a batch of held subjects reads them (#2292): one read for the batch. */
    RowEntryWriter.Rows rows(FusedView v, long tenantId) {
        return withMembers((c, subjects) -> readAll(v, subjects, tenantId), tenantId);
    }

    /**
     * {@code rows}, which also reads another view's rows by one column under {@code tenantId}'s RLS: the members a decision
     * names (#2426), a parent's row (#2425).
     */
    RowEntryWriter.Rows withMembers(RowEntryWriter.Rows rows, long tenantId) {
        return new RowEntryWriter.Rows() {
            @Override
            public Map<String, Map<String, Object>> read(Connection c, List<RowSubject> subjects) throws SQLException {
                return rows.read(c, subjects);
            }

            @Override
            public List<Map<String, Object>> rowsWhere(String view, String column, String key, int limit) {
                return FusedRowReader.this.rowsWhere(view, column, key, tenantId, limit);
            }
        };
    }

    /** At most this many members of one group are read for a decision, plus one to know there were more. */
    static final int MEMBERS_READ = 10_000;

    /**
     * The rows of {@code view} whose {@code column} equals {@code key}, at most {@code limit}: the key's text cast to that
     * column's type — an instant compared as an instant, a number as a number, and an index on the column serves it —
     * under {@code tenantId}'s RLS, as the tenant reads them. In a transaction of its own, as {@link #readAll}. The
     * members a decision names (#2426), the row of a parent Process (#2425).
     */
    List<Map<String, Object>> rowsWhere(String view, String column, String key, long tenantId, int limit) {
        return QuarkusTransaction.requiringNew().call(() -> {
            List<Map<String, Object>> out = new ArrayList<>();
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, tenantId);
                String type = Jdbc.queryOne(c, "FusedRowReader.memberType", "SELECT format_type(atttypid, atttypmod) FROM "
                    + "pg_catalog.pg_attribute WHERE attrelid = to_regclass(?) AND attname = ? AND NOT attisdropped",
                    ps -> {
                        ps.setString(1, view);
                        ps.setString(2, column);
                    }, rs -> rs.getString(1)).orElseThrow(() -> new SQLException("no column " + column));
                String sql = "SELECT * FROM " + quoteTable(view) + " WHERE " + quoteIdent(column) + " = CAST(? AS " + type
                    + ") LIMIT " + limit;
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, key);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) out.add(SourceRows.toMap(rs));
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException(Jdbc.failureText("FusedRowReader.members", e), e);
            }
            return out;
        });
    }

    /** A fused row and its match tuple, as a page of the view gives them. */
    record Fused(FusedKey key, Map<String, Object> content) {}

    /**
     * A page of the view in match order, after {@code after} (null: from the start), read under {@code tenantId}'s RLS:
     * a row Process's baseline (#2287). Each row's match values are the view's columns as text, in UTC, as
     * {@link #key} derives them, so a subject the baseline writes is the one an event evaluates.
     */
    List<Fused> page(FusedView v, EntityViewCompiler.KeysPage keys, FusedKey after, int size, long tenantId) {
        String sql = pageSql(v, keys, after != null);
        return QuarkusTransaction.requiringNew().call(() -> {
            List<Fused> out = new ArrayList<>();
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, tenantId);
                TemporalText.utcSession(c);
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    // never a server-named statement, as readAll (#966): a baseline reads the same SQL page after page
                    ps.unwrap(PGStatement.class).setPrepareThreshold(0);
                    keys.bind(ps, tenantId, after == null ? null : after.values(), size);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            Map<String, Object> row = SourceRows.toMap(rs);
                            List<String> key = new ArrayList<>();
                            for (int i = 0; i < v.matchColumns().size(); i++) key.add((String) row.remove(PAGE_KEY + i));
                            out.add(new Fused(new FusedKey(key), row));
                        }
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException(Jdbc.failureText("FusedRowReader.page", e), e);
            }
            return out;
        });
    }

    /**
     * The page's SQL (#2323), bound by {@code keys.bind}: its keys first, from the sources alone
     * ({@link EntityViewCompiler#keysPage}); then the view read for those keys only. The keys are bound into the view
     * as {@code column = ANY(keys)}, which PostgreSQL pushes below the view's {@code GROUP BY} into each source's
     * index, the way a single-key read is ({@link #readSql}) — never as a join above the view, which would read the
     * whole view and join it to the page. A tuple key is held exact by the semi-join on the page. One statement, so the
     * keys and the rows are one snapshot: every key has its row.
     */
    static String pageSql(FusedView v, EntityViewCompiler.KeysPage keys, boolean after) {
        List<String> cols = v.matchColumns().stream().map(SqlIdentifiers::quoteIdent).toList();
        StringBuilder sql = new StringBuilder("WITH page AS MATERIALIZED (").append(keys.sql(after)).append("),\narr AS MATERIALIZED (SELECT ");
        for (int i = 0; i < cols.size(); i++) sql.append(i == 0 ? "" : ", ").append("array_agg(").append(cols.get(i)).append(") AS a").append(i);
        sql.append(" FROM page)\nSELECT v.*");
        for (int i = 0; i < cols.size(); i++)
            sql.append(", v.").append(cols.get(i)).append("::text AS ").append(quoteIdent(PAGE_KEY + i));
        sql.append("\nFROM ").append(quoteTable(v.view())).append(" v WHERE ")
            .append(keyPredicate(v, "v.", i -> "ANY((SELECT a" + i + " FROM arr)::" + v.matchTypes().get(i) + "[])"))
            .append(" AND (").append(cols.stream().map(c -> "v." + c).collect(Collectors.joining(", "))).append(") IN (SELECT ")
            .append(String.join(", ", cols)).append(" FROM page)\nORDER BY ")
            .append(cols.stream().map(c -> "v." + c).collect(Collectors.joining(", ")));
        return sql.toString();
    }

    /** The alias of a page's i-th match value, as text: a name no Entity column takes (a leading underscore). */
    private static final String PAGE_KEY = "_baseline_key_";
}

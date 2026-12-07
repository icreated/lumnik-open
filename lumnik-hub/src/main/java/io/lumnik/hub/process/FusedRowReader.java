package io.lumnik.hub.process;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.event.EventOutboxRow;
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
     * row belongs to none — a match column that is NULL puts it outside the view.
     *
     * @param keyExprs {@link EntityViewCompiler#matchKeyExpressions} of the event's table
     * @param rowId the hybrid row's id, {@code null} for a dynamic table
     */
    Optional<FusedKey> key(EventOutboxRow row, List<String> keyExprs, String hashColumn, Long rowId) {
        StringBuilder select = new StringBuilder("SELECT ");
        for (int i = 0; i < keyExprs.size(); i++) select.append(i == 0 ? "" : ", ").append(keyExprs.get(i)).append("::text");
        String sql = select + " FROM " + quoteTable(row.getEntity()) + SourceRows.where(hashColumn);
        // a key's text in UTC, as the view casts it (#1325)
        Optional<List<String>> values = Jdbc.transaction(adminDs, "FusedRowReader.key", c -> {
            TemporalText.utcSession(c);
            return Jdbc.queryOne(c, "FusedRowReader.key", sql,
                SourceRows.binder(rowId, row.getTenantId(), row.getEntityKey()), rs -> {
                    List<String> cells = new ArrayList<>();
                    for (int i = 1; i <= keyExprs.size(); i++) cells.add(rs.getString(i));
                    return cells;
                });
        });
        return values.filter(v -> !v.contains(null)).map(FusedKey::new);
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
        StringBuilder sql = new StringBuilder("SELECT * FROM ").append(quoteTable(v.view())).append(" WHERE ");
        for (int i = 0; i < v.matchColumns().size(); i++) {
            if (i > 0) sql.append(" AND ");
            sql.append(quoteIdent(v.matchColumns().get(i))).append(" = ?::").append(v.matchTypes().get(i));
        }
        return sql.toString();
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
        return (c, subjects) -> readAll(v, subjects, tenantId);
    }

    /** A fused row and its match tuple, as a page of the view gives them. */
    record Fused(FusedKey key, Map<String, Object> content) {}

    /**
     * A page of the view in match order, after {@code after} (null: from the start), read under {@code tenantId}'s RLS:
     * a row Process's baseline (#2287). Each row's match values are the view's columns as text, in UTC, as
     * {@link #key} derives them, so a subject the baseline writes is the one an event evaluates.
     */
    List<Fused> page(FusedView v, FusedKey after, int size, long tenantId) {
        StringBuilder sql = new StringBuilder("SELECT *");
        for (int i = 0; i < v.matchColumns().size(); i++)
            sql.append(", ").append(quoteIdent(v.matchColumns().get(i))).append("::text AS ").append(quoteIdent(PAGE_KEY + i));
        sql.append(" FROM ").append(quoteTable(v.view()));
        if (after != null) {
            sql.append(" WHERE (").append(String.join(", ", v.matchColumns().stream().map(SqlIdentifiers::quoteIdent).toList()))
                .append(") > (");
            for (int i = 0; i < v.matchColumns().size(); i++) sql.append(i == 0 ? "" : ", ").append("?::").append(v.matchTypes().get(i));
            sql.append(")");
        }
        sql.append(" ORDER BY ").append(String.join(", ", v.matchColumns().stream().map(SqlIdentifiers::quoteIdent).toList()))
            .append(" LIMIT ?");
        return QuarkusTransaction.requiringNew().call(() -> {
            List<Fused> out = new ArrayList<>();
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, tenantId);
                TemporalText.utcSession(c);
                try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                    // never a server-named statement, as readAll (#966): a baseline reads the same SQL page after page
                    ps.unwrap(PGStatement.class).setPrepareThreshold(0);
                    int next = 1;
                    if (after != null) for (String value : after.values()) ps.setString(next++, value);
                    ps.setInt(next, size);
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

    /** The alias of a page's i-th match value, as text: a name no Entity column takes (a leading underscore). */
    private static final String PAGE_KEY = "_baseline_key_";
}

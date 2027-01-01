package io.lumnik.hub.view;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.sql.TemporalText;
import io.lumnik.hub.sql.TenantRlsScope;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteTable;

/**
 * Reads one kind:View record by its first declared column (the k9s identity), read-only and
 * tenant-isolated — the same boundary as the list (SET LOCAL app.current_tenant + empty search_path).
 * Appends the fused-entity `_conflicts` ledger column when the table has one (probed via
 * information_schema). LIMIT 2 so an ambiguous key (first column not unique) is detectable without
 * over-reading. The key is what the list served, so it is compared as a filter's {@code =} compares (#2867): a timestamp
 * by instant, a number by value, whose texts PostgreSQL writes otherwise. Must run inside the caller's transaction. Key is a bound parameter; identifiers are quoted.
 */
@ApplicationScoped
public class ViewDetailReader {

    private static final int TIMEOUT_S = 5;

    @Inject
    @DataSource("readonly")
    AgroalDataSource readonlyDs;

    public record DetailRow(List<Object> values, String conflictsJson) {}
    public record DetailRead(boolean ledgerPresent, List<DetailRow> rows) {}

    public DetailRead read(long tenantId, ResolvedView rv, String key) {
        List<ResolvedView.Column> cols = rv.columns();
        ViewFilter first = new ViewFilter(cols.get(0).name(), "=", key);
        try (Connection c = readonlyDs.getConnection()) {
            TenantRlsScope.applyTo(c, tenantId);
            Map<String, String> liveTypes = ViewDataReader.liveColumnTypes(c, rv, rv.columns().stream().map(ResolvedView.Column::name).toList());
            boolean ledgerPresent = hasConflictsColumn(c, rv.table());

            StringBuilder sql = new StringBuilder("SELECT ");
            for (int i = 0; i < cols.size(); i++) {
                if (i > 0) sql.append(", ");
                sql.append(quoteIdent(cols.get(i).name()));
            }
            if (ledgerPresent) sql.append(", ").append(quoteIdent("_conflicts")).append("::text");
            sql.append(" FROM ").append(quoteTable(rv.table())).append(" WHERE ")
                .append(ViewDataReader.bound(rv, first, liveTypes).sql())
                // the row whose text is the key itself first: "A" and "A " are two records
                .append(" ORDER BY ").append(quoteIdent(first.column())).append("::text = ? DESC LIMIT 2");

            List<DetailRow> rows = Jdbc.query(c, "ViewDetailReader.read", sql.toString(), ps -> {
                ps.setQueryTimeout(TIMEOUT_S);
                ps.setString(ViewDataReader.bindFilters(ps, rv, List.of(first), liveTypes, 0) + 1, key);
            }, rs -> {
                List<Object> values = new ArrayList<>(cols.size());
                for (int i = 1; i <= cols.size(); i++) values.add(Jdbc.cell(TemporalText.read(rs, i)));
                return new DetailRow(values, ledgerPresent ? rs.getString(cols.size() + 1) : null);
            });
            boolean one = rows.size() == 2 && key.equals(rows.get(0).values().get(0)) && !key.equals(rows.get(1).values().get(0));
            return new DetailRead(ledgerPresent, one ? rows.subList(0, 1) : rows);
        } catch (SQLException e) {
            throw new RuntimeException(Jdbc.failureText("ViewDetailReader.read", e), e);
        }
    }

    static boolean hasConflictsColumn(Connection c, String fqn) {
        int dot = fqn.indexOf('.');
        String schema = dot < 0 ? "" : fqn.substring(0, dot);
        String table = dot < 0 ? fqn : fqn.substring(dot + 1);
        String q = "SELECT 1 FROM information_schema.columns "
                 + "WHERE table_schema = ? AND table_name = ? AND column_name = '_conflicts'";
        return Jdbc.exists(c, "ViewDetailReader.hasConflictsColumn", q, ps -> {
            ps.setString(1, schema);
            ps.setString(2, table);
        });
    }

}

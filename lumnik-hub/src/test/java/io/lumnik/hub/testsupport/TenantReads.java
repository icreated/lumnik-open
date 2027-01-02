package io.lumnik.hub.testsupport;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

/**
 * A test reading an Entity's view or a stored metric's as one tenant. Each holds the rows of the tenant its connection
 * names, on the admin role too, which row-level security does not bind (#2890): a connection that names none reads nothing.
 */
public final class TenantReads {

    private TenantReads() { }

    /** A connection naming {@code tenant} for its one transaction, which closing it ends: the pool gets it back unnamed. */
    public static Connection connection(AgroalDataSource ds, long tenant) throws SQLException {
        Connection c = ds.getConnection();
        try {
            c.setAutoCommit(false);
            name(c, tenant);
            return c;
        } catch (SQLException e) {
            c.close();
            throw e;
        }
    }

    /** {@link Jdbc#query(javax.sql.DataSource, String, String, Jdbc.Binder, Jdbc.RowMapper)} as {@code tenant} reads. */
    public static <T> List<T> query(AgroalDataSource ds, long tenant, String label, String sql, Jdbc.Binder binder,
                                    Jdbc.RowMapper<T> row) {
        return Jdbc.transaction(ds, label, (Jdbc.TxFunction<List<T>>) c -> {
            name(c, tenant);
            return Jdbc.query(c, label, sql, binder, row);
        });
    }

    /** {@code c}'s open transaction reads as {@code tenant} from here on. */
    public static void name(Connection c, long tenant) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT set_config('app.current_tenant', ?, true)")) {
            ps.setString(1, Long.toString(tenant));
            ps.execute();
        }
    }
}

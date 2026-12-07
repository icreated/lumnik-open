package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * The connectors that wrote the rows of a relation (#2146, #2284): the relation is followed down through
 * {@code pg_depend} to the tables beneath it — a fused view to its entity's source tables, an Entity over another's view
 * included — and each table's writers are the tenant's rows of {@code connector.dynamic_table}. Never guessed from a
 * scope: an Entity may publish a table under a scope its writer does not carry (#2048).
 *
 * <p>An error is never an empty answer: « no writer » and « could not read » are two answers, and a caller that must not
 * mistake one for the other (a decision's sources) gets the exception. Admin datasource: the explicit tenant filters
 * are the guard.
 */
@ApplicationScoped
public class RelationWriters {

    /** A connector that wrote the relation's rows. */
    public record Writer(UUID id, String name) {}

    private static final String SQL =
        "WITH RECURSIVE rel(oid) AS ("
        + " SELECT c.oid FROM unnest(?::text[]) q"
        + " JOIN pg_catalog.pg_namespace n ON n.nspname = split_part(q, '.', 1)"
        + " JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid AND c.relname = split_part(q, '.', 2)"
        + " UNION"
        + " SELECT d.refobjid FROM rel"
        + " JOIN pg_catalog.pg_rewrite rw ON rw.ev_class = rel.oid"
        + " JOIN pg_catalog.pg_depend d ON d.objid = rw.oid AND d.classid = 'pg_catalog.pg_rewrite'::regclass"
        + "  AND d.refclassid = 'pg_catalog.pg_class'::regclass AND d.deptype = 'n'"
        + " WHERE d.refobjid <> rel.oid"
        + "), writers AS ("
        + " SELECT DISTINCT dt.connector_id FROM rel"
        + " JOIN pg_catalog.pg_class c ON c.oid = rel.oid"
        + " JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
        + " JOIN connector.dynamic_table dt ON dt.tenant_id = ? AND dt.table_schema = n.nspname AND dt.table_name = c.relname"
        + ") "
        + "SELECT c.id, c.name FROM writers w "
        + "JOIN connector.connector c ON c.id = w.connector_id AND c.tenant_id = ? AND c.deleted_at IS NULL "
        + "ORDER BY c.name";

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    /** The writers of {@code relations} ({@code schema.name}, in the case the hub created them), sorted by name; empty
     *  when nobody wrote them, or when none exists. Any error reading them propagates. */
    public List<Writer> of(long tenant, Collection<String> relations) {
        if (relations.isEmpty()) return List.of();
        String[] names = relations.toArray(String[]::new);
        return Jdbc.query(adminDs, "RelationWriters.of", SQL, ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("text", names));
            ps.setLong(2, tenant);   // the writers
            ps.setLong(3, tenant);   // the connectors
        }, rs -> new Writer(rs.getObject(1, UUID.class), rs.getString(2)));
    }
}

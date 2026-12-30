package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.sql.HubRelations;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.util.ArrayList;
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

    /**
     * {@code rel(oid)}: the relations of the names bound first (a {@code text[]} of {@code schema.name}, unquoted), and
     * every relation beneath them through {@code pg_depend}.
     */
    public static final String BENEATH =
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
        + ")";

    private static final String SQL = BENEATH
        + ", writers AS ("
        + " SELECT DISTINCT dt.connector_id FROM rel"
        + " JOIN pg_catalog.pg_class c ON c.oid = rel.oid"
        + " JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
        + " JOIN connector.dynamic_table dt ON dt.tenant_id = ? AND dt.table_schema = n.nspname AND dt.table_name = c.relname"
        + ") "
        + "SELECT c.id, c.name FROM writers w "
        + "JOIN connector.connector c ON c.id = w.connector_id AND c.tenant_id = ? AND c.deleted_at IS NULL "
        + "ORDER BY c.name";

    /**
     * The tables of data among them — a {@code t_*} one, or one the hybrid writer recorded ({@code hybrid_table}) — and
     * the Entity views ({@code connector.v_*}, #2349), each with whether it is a view: a hybrid table named {@code v_*}
     * before the prefix was reserved ({@code HubRelations}) stays a table.
     */
    private static final String TABLES_AND_ENTITY_VIEWS = BENEATH
        + " SELECT DISTINCT n.nspname || '.' || c.relname, c.relkind = 'v' FROM rel"
        + " JOIN pg_catalog.pg_class c ON c.oid = rel.oid"
        + " JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
        + " WHERE (n.nspname = '" + DynamicTableRegistry.DYNAMIC_SCHEMA + "' AND starts_with(c.relname, '"
        + DynamicTableRegistry.DYNAMIC_PREFIX + "'))"
        + " OR EXISTS (SELECT 1 FROM connector.hybrid_table h"
        + "  WHERE h.table_schema = n.nspname AND h.table_name = c.relname)"
        + " OR (c.relkind = 'v' AND n.nspname = '" + EntityViewCompiler.SCHEMA + "' AND starts_with(c.relname, '"
        + HubRelations.ENTITY_VIEW + "'))"
        + " ORDER BY 1";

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

    /**
     * What a reader of some relations reads beneath them: {@code tables}, the tables of data, and {@code entities}, the
     * name of each Entity whose view is on the way, both sorted.
     */
    public record Beneath(List<String> tables, List<String> entities) {}

    /**
     * What is beneath {@code relations}, theirs included. The tables of data — a connector's {@code t_*} one or a table
     * the hybrid writer recorded, written by this tenant or not — {@code schema.name} in the case the hub created them:
     * the sources a reader of the relations reads (#2343). Never one of the hub's own (an identity, a metric's points):
     * it is no source. The Entities whose views are on the way, for the metrics they join (#2349). Both for
     * {@code MetricWatermark#dateOf} to date. Read on {@code c}, which the caller dates them on. Any error reading them
     * propagates.
     */
    public static Beneath beneath(Connection c, Collection<String> relations) {
        if (relations.isEmpty()) return new Beneath(List.of(), List.of());
        String[] names = relations.toArray(String[]::new);
        record Relation(String name, boolean view) {}
        List<String> tables = new ArrayList<>();
        List<String> entities = new ArrayList<>();
        Jdbc.query(c, "RelationWriters.beneath", TABLES_AND_ENTITY_VIEWS,
            ps -> ps.setArray(1, ps.getConnection().createArrayOf("text", names)),
            rs -> new Relation(rs.getString(1), rs.getBoolean(2))).forEach(r -> {
                if (r.view()) entities.add(EntityViewCompiler.entityNameFromView(r.name()));
                else tables.add(r.name());
            });
        return new Beneath(List.copyOf(tables), List.copyOf(entities));
    }
}

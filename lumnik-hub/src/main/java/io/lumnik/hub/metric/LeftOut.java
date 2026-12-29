package io.lumnik.hub.metric;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityLeftOutSql;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.sql.TenantRlsScope;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;

/**
 * #2720: one thing the Entity leaves out of a result. Either {@code rows} rows of the source {@code table}
 * ({@code schema.name}) without their key, {@code accepted} when that source says they are ordinary; or {@code rows}
 * rows of the Entity whose {@code column}, which the figure depends on, is in a unit the hub does not know.
 */
@JsonInclude(Include.NON_NULL)
public record LeftOut(String table, String column, long rows, boolean accepted) {

    private static final ObjectMapper JSON = Mappers.reading().build();

    /**
     * What {@code v}'s result leaves out for {@code tenant}, on the build's connection, in its snapshot, once its points
     * are written: the reader's literal settings are pinned here for the filters, as the compute view was created under
     * them. A row counts when the metric's own filters cannot put it outside.
     */
    static List<LeftOut> count(Connection c, long tenant, Validated v) throws SQLException {
        TenantRlsScope.pinReaderSession(c);
        EntityLeftOutSql entity = new EntityLeftOutSql(c, tenant, v.m().entity());
        String within = MetricCompiler.within(v, entity);
        List<LeftOut> out = new ArrayList<>(Jdbc.query(c, "LeftOut.keyless", "SELECT " + quoteIdent(EntityLeftOutSql.TABLE)
            + ", " + quoteIdent(EntityLeftOutSql.ACCEPTED) + ", count(*) FROM "
            + MetricCompiler.from(v, "(" + entity.keyless(MetricCompiler.columnsTested(v.m())) + ") v") + " WHERE " + within
            + " GROUP BY 1, 2 ORDER BY 1, 2", ps -> {}, rs -> new LeftOut(rs.getString(1), null, rs.getLong(3), rs.getBoolean(2))));
        Set<String> read = MetricCompiler.columnsRead(v.m());
        Optional<String> unread = entity.unread(read);
        if (unread.isPresent())
            out.addAll(Jdbc.query(c, "LeftOut.unread", "SELECT l._lumnik_column, count(*) FROM "
                + MetricCompiler.from(v, "(" + unread.get() + ") v") + " CROSS JOIN LATERAL (SELECT DISTINCT u FROM unnest("
                + quoteIdent(EntityLeftOutSql.LOST) + ") u) l(_lumnik_column) WHERE "
                + MetricCompiler.withinReading(v, "l._lumnik_column", entity)
                + " GROUP BY 1 ORDER BY 1", ps -> {},
                rs -> new LeftOut(null, rs.getString(1), rs.getLong(2), false)));
        return List.copyOf(out);
    }

    /** As {@code core.metric_generation.left_out} stores it. */
    static String stored(List<LeftOut> leftOut) {
        try {
            return JSON.writeValueAsString(leftOut);
        } catch (IOException e) {
            throw new IllegalStateException("what a result leaves out did not write as JSON", e);
        }
    }

    /** {@link #stored}'s text read back; null for a result with no counts, or a text this hub does not read. */
    public static List<LeftOut> parse(String stored) {
        if (stored == null) return null;
        try {
            return JSON.readValue(stored, new TypeReference<List<LeftOut>>() {});
        } catch (IOException e) {
            return null;
        }
    }

    /** The same, its table not named. */
    LeftOut unnamed() {
        return new LeftOut(null, column, rows, accepted);
    }
}

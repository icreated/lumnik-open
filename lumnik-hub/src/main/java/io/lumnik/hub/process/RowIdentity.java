package io.lumnik.hub.process;

import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.connector.mapping.writer.SourceKeyIndex;
import io.lumnik.hub.workflow.entry.EntryWriters;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/**
 * What a row Process's subject stays across a change of its row (#2287) — whether « entry » means what it says.
 * {@code ENTITY_KEY}: an Entity view, its match key. {@code DECLARED_KEY}: a table whose rows are kept by a key and
 * updated in place, so a row's {@code id} survives a change of its content: every endpoint of the tenant writing it
 * writes by a key (#2292); with none left, a hybrid table the hub made, or a dynamic one with the tenant's key index
 * (#1196). {@code ROW_VERSION}: a table without a key, a one-shot load's among them (#2704), where each changed content is a new row, and so a new subject that may decide again.
 */
public enum RowIdentity {
    ENTITY_KEY, DECLARED_KEY, ROW_VERSION;

    /**
     * What the apply answers for a {@code ROW_VERSION} table, word for word (plan review 2, reworded once it was found
     * that only {@code jdbc-generic} declares a key): an Entity first, since a csv source cannot declare one.
     */
    public static final String NO_KEY_WARNING = "This table has no declared key. Each changed version is observed as a "
        + "new row and may decide again. Watch an Entity matched on the document's key, or declare pk_columns on a "
        + "jdbc-generic connector, for stable entry semantics.";

    /**
     * What is declared, not only what has run (#2292): the tenant's endpoints writing the table, run yet or not, every
     * one by a key — one that does not adds a new row per version; with none left, what they made.
     *
     * @param table {@code schema.name}, as a Process names its table
     */
    public static RowIdentity of(Connection c, long tenant, String table, boolean entityView) throws SQLException {
        if (entityView) return ENTITY_KEY;
        int dot = table.indexOf('.');
        List<EntryWriters.Path> writers = EntryWriters.writersOf(c, tenant, table);
        boolean keyed = writers.isEmpty()
            ? DynamicTableRegistry.ownsHybridTable(c, table.substring(0, dot), table.substring(dot + 1))
                || SourceKeyIndex.declaredKey(c, table, tenant).isPresent()
            : writers.stream().allMatch(EntryWriters.Path::keyed);
        return keyed ? DECLARED_KEY : ROW_VERSION;
    }
}

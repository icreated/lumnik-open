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
 * updated in place, so a row's {@code id} survives a change of its content — a dynamic table with its key index for
 * the tenant (#1196) or every endpoint of the tenant writing it writing by a key (#2292), and every hybrid table (its writer upserts on {@code external_id}, and an item without
 * {@code unique_key} is refused at write: {@code HybridJsonbWriterIT}). {@code ROW_VERSION}: a table without a key,
 * where each changed content is a new row, and so a new subject that may decide again.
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
     * What is declared, not only what has run (#2292): a key is proven by a hybrid table the hub made; else by the
     * tenant's endpoints writing the table, run yet or not, when every one writes by a key — one that does not adds a
     * new row per version; else, none left, by the tenant's key index on it (its endpoint gone).
     *
     * @param table {@code schema.name}, as a Process names its table
     */
    public static RowIdentity of(Connection c, long tenant, String table, boolean entityView) throws SQLException {
        if (entityView) return ENTITY_KEY;
        int dot = table.indexOf('.');
        if (DynamicTableRegistry.ownsHybridTable(c, table.substring(0, dot), table.substring(dot + 1))) return DECLARED_KEY;
        List<EntryWriters.Path> writers = EntryWriters.writersOf(c, tenant, table);
        boolean keyed = writers.isEmpty() ? SourceKeyIndex.declaredKey(c, table, tenant).isPresent()
            : writers.stream().allMatch(EntryWriters.Path::keyed);
        return keyed ? DECLARED_KEY : ROW_VERSION;
    }
}

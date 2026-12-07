package io.lumnik.hub.process;

import io.lumnik.hub.sql.ManagedIndex.Spec;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

/**
 * One way a change outside an Entity's sources reaches its fused rows (#1834, #2288): a lookup row's key, or a metric
 * group's key, selects the rows of one source whose join columns meet it, and each of those rows is the match key of a
 * fused row to evaluate. What a fan-out work row names ({@link #target}) and pages through.
 */
sealed interface Reach permits LookupReach, MetricReach {

    /** Which reach this is, stable across events: the work rows are unique on it. */
    String target();

    /** The index that serves the reverse read. */
    Spec index();

    /** The source table the reverse read pages through. */
    String sourceTable();

    /** The match key's expressions on the source, as the view groups it. */
    List<String> matchKeys();

    /** {@code FROM … WHERE …}: the source's rows the key reaches, under an explicit tenant. */
    String fromWhere();

    /** How many fused rows the key reaches; {@link #bind} binds its parameters. */
    default String countSql() {
        return "SELECT count(*) FROM (SELECT DISTINCT " + canonical(matchKeys()) + fromWhere() + ") k";
    }

    /**
     * One page of the keys reached, after the cursor when {@code afterCursor}, in key order: {@code ck} then each match
     * value as text. The read is candidates: the view read, under RLS, decides the truth.
     */
    default String pageSql(boolean afterCursor) {
        StringBuilder select = new StringBuilder("SELECT ").append(canonical(matchKeys())).append(" AS ck");
        for (String k : matchKeys()) select.append(", (").append(k).append(")::text");
        return "SELECT DISTINCT * FROM (" + select + fromWhere() + ") k" + (afterCursor ? " WHERE ck > ?" : "")
            + " ORDER BY ck LIMIT ?";
    }

    /** Binds the key the work row holds and the tenant, from the first parameter: the index of the next one. */
    int bind(PreparedStatement ps, long tenant, String key) throws SQLException;

    /**
     * The match key's canonical form, in SQL: {@code MatchKeyEncoding.encode} written as an expression, so the order of
     * the keys is the database's (the cursor is a keyset on it) and the value is the one the view's {@code _canonical_key}
     * holds. {@code COLLATE "C"} makes the order the bytes', whatever the database's locale.
     */
    static String canonical(List<String> matchKeys) {
        StringBuilder sql = new StringBuilder("('").append(matchKeys.size()).append("'");
        for (String k : matchKeys) {
            sql.append(" || '|' || octet_length((").append(k).append(")::text) || ':' || (").append(k).append(")::text");
        }
        return sql.append(") COLLATE \"C\"").toString();
    }
}

package io.lumnik.hub.api.connector.handler;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.jdbc.JdbcConnectorType;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.connector.mapping.writer.TableAnew;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.lumnik.hub.validator.ValidationError;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * What an apply says when it changes how rows are written and the table already holds some (#2859): the next run would
 * write them again beside the old ones, or fail, and neither says why. A warning, with the gesture; the hub changes no row
 * an apply did not name.
 */
final class RowsUnderTheOldManifest {

    private RowsUnderTheOldManifest() {}

    /** Whether the table holds a row of the tenant's. What another tenant keeps there is not this caller's to learn. */
    static boolean holds(AgroalDataSource admin, String table, long tenant) {
        String fqn = SqlIdentifiers.quoteTable(table);
        return Jdbc.exists(admin, "RowsUnderTheOldManifest.holds", "SELECT 1 WHERE to_regclass(?) IS NOT NULL",
                ps -> ps.setString(1, fqn))
            && Jdbc.exists(admin, "RowsUnderTheOldManifest.holds", "SELECT 1 FROM " + fqn + " WHERE tenant_id = ? LIMIT 1",
                ps -> ps.setLong(1, tenant));
    }

    /** A csv-file connector that adds to its table reads its files again, and a row its new mapping writes otherwise is new. */
    static ValidationError mapping(String connector, String table) {
        return warning("spec.mapping", "the mapping changed, and " + table + " holds rows written with the old one: the next run reads"
            + " again every file still in the folder, and adds each row it now writes differently beside the old one",
            "to write them once, " + TableAnew.recipe(connector) + ". A file a run moved or deleted has to be put back first");
    }

    /** A rest-generic endpoint finds a row by its key: under another one, it finds none of those it wrote. */
    static List<ValidationError> uniqueKey(AgroalDataSource admin, long tenant, String connector, String endpoint, int at,
                                           Map<String, Object> before, Map<String, Object> after) {
        if (before == null) return List.of();
        HybridJsonbSpec old = target(before);
        HybridJsonbSpec now = target(after);
        if (old == null || now == null || !old.table().equals(now.table())
            || Objects.equals(old.uniqueKeyPath(), now.uniqueKeyPath()) && old.uniqueKeyTransform().equals(now.uniqueKeyTransform())
            || !holds(admin, now.table(), tenant)) return List.of();
        String ep = connector + "/" + endpoint;
        return List.of(warning("spec.endpoints[" + at + "].target.unique_key", "unique_key changed, and " + now.table()
            + " holds rows known by the old one: the next run adds every row it reads beside them",
            "to write them once, run `lm endpoint purge " + ep + "`, then `lm endpoint reset-cursor " + ep
                + "`, then the connector"));
    }

    /** The endpoint's target, null when it does not read: one stored under older rules must not stop the apply that corrects it. */
    private static HybridJsonbSpec target(Map<String, Object> config) {
        if (!(config.get("target") instanceof Map<?, ?> t)) return null;
        @SuppressWarnings("unchecked") Map<String, Object> target = (Map<String, Object>) t;
        try {
            return HybridJsonbSpec.fromTargetConfig(target);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /** A jdbc-generic table keeps the names its rows landed under: under a new name, those rows have nothing. */
    static List<ValidationError> rename(AgroalDataSource admin, long tenant, String connector, int at,
                                        Map<String, Object> before, Map<String, Object> after) {
        String target = JdbcConnectorType.hubName(after);
        if (before == null || !Objects.equals(JdbcConnectorType.hubName(before), target)) return List.of();
        String table = "connector.t_" + target;   // as the writer names it, letter for letter
        Map<?, ?> old = renames(before);
        Map<?, ?> now = renames(after);
        TreeSet<String> moved = new TreeSet<>();
        for (Map<?, ?> side : List.of(old, now)) {
            side.keySet().forEach(k -> {
                String column = String.valueOf(k);
                if (!Objects.equals(hubName(old, column), hubName(now, column))) moved.add(column);
            });
        }
        if (moved.isEmpty() || !holds(admin, table, tenant)) return List.of();
        return List.of(warning("spec.source.tables[" + at + "].rename", "the name of " + String.join(", ", moved) + " changed, and "
            + table + " holds rows under the old one: they have nothing under the new name until they are read "
            + "again, and the runs fail when it is a column of the key",
            "to give them the new name, " + TableAnew.recipe(connector)));
    }

    private static Map<?, ?> renames(Map<String, Object> config) {
        return config.get("rename") instanceof Map<?, ?> m ? m : Map.of();
    }

    private static Object hubName(Map<?, ?> renames, String column) {
        Object name = renames.get(column);
        return name == null ? column : name;
    }

    private static ValidationError warning(String path, String message, String gesture) {
        return new ValidationError(path, ValidationError.Severity.WARNING, message, List.of(gesture));
    }
}

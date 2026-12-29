package io.lumnik.hub.connector.mapping.writer;

import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.sql.HubRelations;
import io.lumnik.hub.sql.SqlIdentifiers;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Specification for hybrid JSONB storage: promoted typed columns + raw {@code data JSONB} payload.
 *
 * @param table         Fully-qualified target table, e.g. {@code ext.stripe_charges}
 * @param uniqueKeyPath JsonPath to extract the external idempotency key from each item; {@code null} when none is
 *                      declared, a row then being known by its whole content, its {@code row_hash} (#2704)
 * @param promote       Columns to extract and store in typed Postgres columns
 * @param uniqueKeyTransform the transform the key's value goes through, as a promote entry's (#1630)
 */
public record HybridJsonbSpec(String table, String uniqueKeyPath, List<PromotedColumn> promote,
                              Optional<Transform> uniqueKeyTransform) {

    /**
     * The run that last changed a row (#2164): the hybrid table's counterpart of a {@code t_*} table's {@code _run_id},
     * which a run's incremental resolution reads by. Never {@code _run_id}: that name makes an entity view read the
     * table as one keeping its row history. {@code NULL} is unknown: a row no run has changed since the column came.
     */
    public static final String RUN_COLUMN = "_changed_run_id";

    /**
     * Who last changed a row (#2812): its connector, its endpoint and its run, which the writer moves together, with the
     * row's content. A connector delete picks its rows by the first, an endpoint purge by the second.
     */
    static final List<String> AUTHOR_COLUMNS = List.of("connector_id", "endpoint_id", RUN_COLUMN);

    /** The columns of a hybrid table before the promoted ones, in table order. */
    static final List<TableColumn> LEADING_COLUMNS = List.of(
        new TableColumn("id", "BIGSERIAL PRIMARY KEY"),
        new TableColumn("tenant_id", "BIGINT NOT NULL"),
        new TableColumn("external_id", "TEXT NOT NULL"));

    /** The columns after them, in table order. */
    static final List<TableColumn> TRAILING_COLUMNS = List.of(
        new TableColumn("row_hash", "TEXT"),
        new TableColumn("data", "JSONB NOT NULL"),
        new TableColumn("indexed_at", "TIMESTAMPTZ DEFAULT now()"),
        new TableColumn("connector_id", "UUID NOT NULL"),
        new TableColumn("endpoint_id", "UUID NOT NULL"),
        new TableColumn(RUN_COLUMN, "UUID"));

    /**
     * The columns every hybrid table carries around the promoted ones — the names of {@link #LEADING_COLUMNS} and
     * {@link #TRAILING_COLUMNS}, which {@link HybridJsonbWriter#createTableSql} writes. A promote entry named like one
     * would die at the first run on "column specified more than once" (#1781).
     */
    public static final Set<String> RESERVED_COLUMNS = TableColumn.namesOf(LEADING_COLUMNS, TRAILING_COLUMNS);

    /**
     * The schemas a hybrid target may take (#1989): {@code ext}, and {@code connector} where an Entity fuses it (#1627).
     * The writer runs its DDL on the target as {@code lumnik_admin}; any other schema would hand it the platform's own
     * tables ({@code identity}, {@code platform}, {@code core}, {@code rag}, {@code pg_catalog}).
     */
    private static final Set<String> TARGET_SCHEMAS =
        Set.of(DynamicTableRegistry.HYBRID_SCHEMA, DynamicTableRegistry.DYNAMIC_SCHEMA);

    /** What a refusal names: the hub's reserved prefixes, as {@link HubRelations#RESERVED_PREFIXES} lists them. */
    private static final String RESERVED = String.join(" or ", HubRelations.RESERVED_PREFIXES);

    /**
     * Why {@code table} cannot be a hybrid target, or empty: a plain {@code schema.table} pair under one of
     * {@link #TARGET_SCHEMAS}, and, under connector, not a name of the views the hub compiles
     * ({@link HubRelations#RESERVED_PREFIXES}: the entities', the metrics', #2150): a hybrid table taking one first
     * breaks the Entity or the Metric that later needs it. {@code connector.t_*} is not reserved: a hybrid target
     * under connector is named {@code t_<name>} on purpose, for a Workflow to watch and an Entity to fuse (#1820). The record's own
     * rule, and the validator's ({@code spec.endpoints[i].target.table}), and the purge door's.
     */
    public static Optional<String> targetProblem(String table) {
        int dot = table == null ? -1 : table.indexOf('.');
        boolean allowed = dot > 0 && SqlIdentifiers.isPlainQualifiedIdentifier(table)
            && TARGET_SCHEMAS.contains(table.substring(0, dot)) && !reservedByTheHub(table, dot);
        return allowed ? Optional.empty() : Optional.of("must be ext.<name> or connector.<name>, a connector name not"
            + " starting with " + RESERVED + " (letters, digits, underscore; not starting with a digit)");
    }

    private static boolean reservedByTheHub(String table, int dot) {
        String name = table.substring(dot + 1);
        return table.substring(0, dot).equals(DynamicTableRegistry.DYNAMIC_SCHEMA)
            && HubRelations.RESERVED_PREFIXES.stream().anyMatch(name::startsWith);
    }

    /**
     * Carries the DDL-injection and schema guard ({@link #targetProblem}): {@code table} goes verbatim into
     * admin-datasource DDL, so no caller, the parser or another, builds a spec around anything else.
     */
    public HybridJsonbSpec {
        Optional<String> problem = targetProblem(table);
        if (problem.isPresent()) throw new ConfigValidationException("target.table " + problem.get() + ": " + table);
    }

    public HybridJsonbSpec(String table, String uniqueKeyPath, List<PromotedColumn> promote) {
        this(table, uniqueKeyPath, promote, Optional.empty());
    }

    /**
     * The one parser of the endpoint {@code target} block — every reader consumes THIS,
     * never a private re-parse (a third inline copy once silently dropped {@code transform}).
     * The table is checked by the record itself, whatever builds it.
     */
    @SuppressWarnings("unchecked")
    public static HybridJsonbSpec fromTargetConfig(Map<String, Object> t) {
        if (t == null) throw new ConfigValidationException("endpoint config missing 'target'");
        String table = t.get("table") instanceof String s ? s : null;   // anything else is refused as no name
        // A path, or { path, transform } (#1630): Spring Data REST names an item only by its self link.
        Object rawKey = t.get("unique_key");
        Map<String, Object> keyObject = rawKey instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        String key = rawKey instanceof Map ? (String) keyObject.get("path") : (String) rawKey;
        List<PromotedColumn> promote = promotedColumns((List<Map<String, Object>>) t.getOrDefault("promote", List.of()));
        return new HybridJsonbSpec(table, key, promote, transform(keyObject.get("transform")));
    }

    /** The one parser of a {@code promote} list — rest's {@code target.promote}, kafka's {@code spec.promote} (#1777). */
    public static List<PromotedColumn> promotedColumns(List<Map<String, Object>> rawPromote) {
        List<PromotedColumn> promote = new ArrayList<>();
        for (Map<String, Object> p : rawPromote) {
            promote.add(new PromotedColumn(
                (String) p.get("name"),
                (String) p.get("path"),
                SqlType.valueOf(String.valueOf(p.get("type")).toUpperCase(Locale.ROOT)),
                transform(p.get("transform"))));
        }
        return promote;
    }

    private static Optional<Transform> transform(Object raw) {
        return raw != null ? Optional.of(Transform.valueOf(String.valueOf(raw).toUpperCase(Locale.ROOT))) : Optional.empty();
    }

    public record PromotedColumn(String name, String jsonPath, SqlType type, Optional<Transform> transform) {}

    public enum SqlType {
        TEXT("TEXT"),
        BIGINT("BIGINT"),
        INTEGER("INTEGER"),
        BOOLEAN("BOOLEAN"),
        DECIMAL("NUMERIC"),
        TIMESTAMPTZ("TIMESTAMPTZ"),
        DATE("DATE"),
        JSONB("JSONB");

        public final String ddl;

        SqlType(String ddl) { this.ddl = ddl; }
    }

    public enum Transform {
        /** Interprets the source value as Unix epoch SECONDS. For milliseconds, divide by 1000 upstream or add FROM_EPOCH_MILLIS in v2. */
        FROM_EPOCH,
        PARSE_ISO8601,
        TO_LOWER,
        TO_UPPER,
        TRIM,
        TO_JSON_STRING,
        /** A number with a unit suffix ({@code 100m}, {@code 64Mi}, {@code 99827146n}) in its base unit (#1618). */
        PARSE_QUANTITY,
        /** The last segment of a link's path, percent-decoded — the id of a resource named by its URL (#1630). */
        LAST_PATH_SEGMENT,
        /** An OData v2 date, {@code /Date(<ms>)/} or {@code /Date(<ms>±<minutes>)/}, as the UTC instant it names (#1826). */
        FROM_ODATA_DATE
    }
}

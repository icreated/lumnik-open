package io.lumnik.hub.connector.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import io.lumnik.common.json.Mappers;
import io.lumnik.hub.connector.api.ItemWriter;
import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.ScriptVersion;
import io.lumnik.hub.connector.api.types.WriteOutcome;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.mapping.writer.DynamicTableWriter;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.PromotedColumn;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbWriter;
import io.lumnik.hub.connector.mapping.writer.SchemaInferrer;
import io.lumnik.hub.validator.ValidationError;
import io.lumnik.hub.validator.ValidationError.Severity;
import io.lumnik.hub.validator.common.PromoteEntries;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;

import static io.lumnik.hub.json.JsonNodes.absent;
import static io.lumnik.hub.json.JsonNodes.blankOrNull;

/**
 * {@code source.tables[].promote} (#2120): one key of a JSON source column read into a column of its own. Since
 * Odoo 16 a translated field is one JSON per row, one key per language; {@code { name: name_fr, column: name,
 * path: $.fr_FR, fallback: $.en_US, type: text }} lands the French name beside the JSON it came from.
 *
 * <p>Rest's and kafka's grammar ({@link PromoteEntries}), read by their machinery
 * ({@link HybridJsonbWriter#promotedValue}, {@link HybridJsonbWriter#converted}), plus two keys of its own:
 * {@code column} is the source column holding the JSON — a PostgreSQL {@code jsonb}, an Oracle CLOB, any text —
 * and {@code fallback} a second path, read when the first gives nothing. A text that is not JSON, or a value that
 * is an object or a list, is NULL and one cell error, as any promoted value that does not read.
 */
public final class JdbcPromote {
    private JdbcPromote() {}

    static final String KEY = "promote";

    private static final ObjectMapper JSON = Mappers.writing().build();

    /** An entry's keys: a misspelt one would be ignored by the run, so it is refused. */
    private static final List<String> KEYS = List.of("name", "column", "path", "fallback", "type", "transform");

    /**
     * A {@code rename} onto a promoted column would replace its values: the rename runs after the promotion.
     * {@code at} is where the refusal points.
     */
    public static List<ValidationError> checkRename(JsonNode promote, JsonNode rename, String at) {
        List<ValidationError> errs = new ArrayList<>();
        if (!promote.isArray() || !rename.isObject()) return errs;
        for (JsonNode e : promote) {
            String name = e.path("name").asText();
            rename.fields().forEachRemaining(r -> {
                if (!name.isEmpty() && r.getValue().asText().equals(name)) errs.add(new ValidationError(at, Severity.ERROR,
                    "rename puts '" + r.getKey() + "' onto '" + name + "', the column promote writes",
                    List.of("Name the promoted column otherwise")));
            });
        }
        return errs;
    }

    /** One entry: the column it reads, the column it writes, and its two compiled paths (the fallback may be null). */
    record Entry(String column, PromotedColumn col, JsonPath path, JsonPath fallback) {}

    /** The refusals of a table's promote list: the apply door reports them all, the run throws the first. */
    public static List<ValidationError> check(JsonNode promote, String p) {
        List<ValidationError> errs = new ArrayList<>();
        PromoteEntries.check(promote, p, /* mapped */ false,
            List.of("Write which key of the JSON column to read, e.g. path: $.fr_FR"),
            DynamicTableWriter.SYSTEM_COLUMNS, errs);
        if (!promote.isArray()) return errs;
        for (int i = 0; i < promote.size(); i++) {
            JsonNode e = promote.get(i);
            if (!e.isObject()) continue;   // refused above
            String at = p + "[" + i + "]";
            e.fieldNames().forEachRemaining(key -> {
                if (!KEYS.contains(key)) errs.add(new ValidationError(at + "." + key, Severity.ERROR,
                    "unknown promote key '" + key + "' (allowed: " + String.join(", ", KEYS) + ")", List.of()));
            });
            JsonNode column = e.path("column");
            if (blankOrNull(column) || !column.isTextual()) {
                errs.add(new ValidationError(at + ".column", Severity.ERROR,
                    "column is required: the source column that holds the JSON", List.of("Example: column: name")));
            } else if (column.asText().equals(e.path("name").asText())) {
                errs.add(new ValidationError(at + ".name", Severity.ERROR,
                    "the promoted column needs a name of its own — the source column '" + column.asText() + "' stays",
                    List.of("Example: name: " + column.asText() + "_fr")));
            }
            JsonNode fallback = e.path("fallback");
            if (!absent(fallback)) {
                PromoteEntries.checkJsonPath(fallback.isTextual() ? fallback.asText() : "", at + ".fallback",
                    "Example: fallback: $.en_US", errs);
            }
            if ("jsonb".equalsIgnoreCase(e.path("type").asText())) {
                errs.add(new ValidationError(at + ".type", Severity.ERROR,
                    "jdbc promotes a scalar — the whole JSON already lands in its source column",
                    List.of("Promote one value of it, e.g. path: $.fr_FR, type: text")));
            }
        }
        return errs;
    }

    @SuppressWarnings("unchecked") // the persisted table config, refused by check() when not a list of maps
    static List<Entry> entries(Map<String, Object> config) {
        Object raw = config.get(KEY);
        if (raw == null) return List.of();
        check(JSON.valueToTree(raw), KEY).stream().findFirst().ifPresent(e -> {
            throw new ConfigValidationException("config key '" + e.path() + "' " + e.message());
        });
        List<Map<String, Object>> list = (List<Map<String, Object>>) raw;
        List<PromotedColumn> cols = HybridJsonbSpec.promotedColumns(list);
        List<Entry> entries = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            PromotedColumn col = cols.get(i);
            Object fallback = list.get(i).get("fallback");
            entries.add(new Entry((String) list.get(i).get("column"), col, JsonPath.compile(col.jsonPath()),
                fallback == null ? null : JsonPath.compile((String) fallback)));
        }
        return entries;
    }

    /** Each promoted column's declared type — the hint for a chunk where every value is NULL. */
    static Map<String, String> typeHints(List<Entry> entries) {
        return SchemaInferrer.typeHints(entries.stream().map(Entry::col).toList());
    }

    /** The rows to write, and how many promoted cells did not read (each one NULL). */
    record Rows(List<Map<String, Object>> rows, long unreadable) {}

    /** Each row with its promoted columns added; the rows read from the source are not touched. */
    static Rows apply(List<Entry> entries, List<Map<String, Object>> rows) {
        if (entries.isEmpty() || rows.isEmpty()) return new Rows(rows, 0);
        refuseColumnsTheSourceDoesNotFit(entries, rows.getFirst());
        long unreadable = 0;
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> source : rows) {
            Map<String, Object> row = new LinkedHashMap<>(source);
            Map<String, Object> documents = new HashMap<>();   // each JSON column parsed once, whatever reads it
            for (Entry e : entries) {
                if (!documents.containsKey(e.column())) documents.put(e.column(), document(source.get(e.column())));
                Object value = value(e, documents.get(e.column()));
                if (value == HybridJsonbWriter.UNREADABLE) {
                    unreadable++;
                    value = null;
                }
                row.put(e.col().name(), value);
            }
            out.add(row);
        }
        return new Rows(out, unreadable);
    }

    /** The first non-null of path and fallback, as the declared type; {@link HybridJsonbWriter#UNREADABLE} if not. */
    private static Object value(Entry e, Object document) {
        Object value = HybridJsonbWriter.promotedValue(document, e.path(), e.col());
        if (value == null && e.fallback() != null) value = HybridJsonbWriter.promotedValue(document, e.fallback(), e.col());
        if (value instanceof Map<?, ?> || value instanceof List<?>) return HybridJsonbWriter.UNREADABLE;
        return HybridJsonbWriter.converted(value, e.col().type());
    }

    /** A jsonb column comes back as the driver's own object, whose text is the JSON; a CLOB as a String. */
    private static Object document(Object cell) {
        return HybridJsonbWriter.parsedDocument(cell == null ? null : cell.toString());
    }

    /**
     * Known only once the source answers: a {@code column} it does not have would promote NULL on every row, and a
     * {@code name} it already has would replace that column's values. Either is the run's failure, named.
     */
    private static void refuseColumnsTheSourceDoesNotFit(List<Entry> entries, Map<String, Object> row) {
        for (Entry e : entries) {
            if (!row.containsKey(e.column())) {
                throw new ConfigValidationException("promote reads column '" + e.column()
                    + "', which the source table does not have (it has " + String.join(", ", row.keySet()) + ")");
            }
            if (row.containsKey(e.col().name())) {
                throw new ConfigValidationException("promote names column '" + e.col().name()
                    + "', which the source table already has — name the promoted column otherwise");
            }
        }
    }

    /** {@code inner} writing each row with its promoted columns, and counting the cells that did not read. */
    static ItemWriter<Map<String, Object>> promoting(List<Entry> entries, ItemWriter<Map<String, Object>> inner) {
        if (entries.isEmpty()) return inner;
        return new ItemWriter<>() {
            private long cellErrors;
            private List<Map<String, Object>> prepared;   // the chunk prepare() saw, and its rows
            private Rows preparedRows;

            /** The engine prepares, then writes, the same chunk: it is promoted once. */
            private Rows promoted(List<Map<String, Object>> items) {
                if (items != prepared) {
                    prepared = items;
                    preparedRows = apply(entries, items);
                }
                return preparedRows;
            }

            @Override
            public WriteOutcome write(List<Map<String, Object>> items, ConnectorContext ctx) {
                Rows rows = promoted(items);
                prepared = null;
                cellErrors += rows.unreadable();
                return inner.write(rows.rows(), ctx);
            }

            @Override
            public JsonNode prepare(List<Map<String, Object>> records, ConnectorContext ctx, JsonNode carryIn,
                                    boolean startsAFile) {
                return inner.prepare(promoted(records).rows(), ctx, carryIn, startsAFile);
            }

            @Override
            public long drainCellErrors() {
                long mine = cellErrors;
                cellErrors = 0;
                return mine + inner.drainCellErrors();
            }

            @Override
            public SequencedSet<ScriptVersion> drainScripts() { return inner.drainScripts(); }

            @Override
            public void close() { inner.close(); }
        };
    }
}

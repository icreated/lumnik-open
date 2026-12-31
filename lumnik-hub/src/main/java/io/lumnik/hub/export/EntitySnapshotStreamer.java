package io.lumnik.hub.export;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.unit.Conversion;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.export.format.ColumnFormatter;
import io.lumnik.hub.metric.MetricReader;
import io.lumnik.hub.unit.UnitSql;
import io.lumnik.hub.view.ColumnKind;
import io.lumnik.hub.view.ViewFilter;
import jakarta.enterprise.context.ApplicationScoped;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.QuoteMode;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;

/**
 * Reads a canonical entity's rows through an RLS-scoped connection and streams them out as CSV in
 * bounded batches — {@code FETCH_SIZE} rows held by the JDBC cursor at a time, each written out
 * row-by-row as read — never the whole result set materialized at once. Shared by the one-shot
 * download door ({@code EntitySnapshotDownloadResource}) and, later, the managed-delivery runner
 * ticket; see the design doc for why this class takes no {@code ExportManifest}.
 */
@ApplicationScoped
public class EntitySnapshotStreamer {

    static final int FETCH_SIZE = 500;

    /**
     * columns/orderColumns non-empty, no duplicates, orderColumns ⊆ columns, columns and every
     * filter column ⊆ entity.viewColumns() (its canonical columns, and those it joins from metrics, #2288). A violation is a caller bug (IllegalArgumentException), not a
     * request the engine is validating on the request's behalf — see the design doc's "hidden
     * sort key" reasoning for why orderColumns ⊆ columns specifically matters.
     */
    void validate(List<String> columns, List<String> orderColumns, List<ExportManifest.Filter> filter,
                  EntityManifest entity) {
        if (columns == null || columns.isEmpty())
            throw new IllegalArgumentException("columns must not be empty");
        if (orderColumns == null || orderColumns.isEmpty())
            throw new IllegalArgumentException("orderColumns must not be empty");
        Set<String> columnSet = new HashSet<>(columns);
        if (columnSet.size() != columns.size())
            throw new IllegalArgumentException("columns must not contain duplicates");
        if (new HashSet<>(orderColumns).size() != orderColumns.size())
            throw new IllegalArgumentException("orderColumns must not contain duplicates");
        if (!columnSet.containsAll(orderColumns))
            throw new IllegalArgumentException("orderColumns must be a subset of columns");
        Set<String> viewColumns = new HashSet<>(entity.viewColumns());
        if (!viewColumns.containsAll(columns))
            throw new IllegalArgumentException("columns must be a subset of entity.viewColumns()");
        for (ExportManifest.Filter f : filter)
            if (!viewColumns.contains(f.column()))
                throw new IllegalArgumentException("filter columns must be a subset of entity.viewColumns()");
    }

    /**
     * Reads {@code entity}'s rows for the given projection/order through {@code c} (already
     * RLS-scoped by the caller — see the design doc for why this class opens neither the
     * connection nor the transaction) and streams them as CSV in {@code format} into
     * {@code sink}: its delimiter, and a header record only when {@code format.header()} is true.
     * The download door passes {@link ExportManifest.Format#DEFAULT}; a managed run, its
     * manifest's {@code spec.format}. Never closes {@code sink}.
     */
    public SnapshotStats stream(Connection c, EntityManifest entity, SnapshotShape shape,
                                List<String> orderColumns, ExportManifest.Format format,
                                OutputStream sink) throws SQLException, IOException {
        List<String> columns = shape.columns();
        validate(columns, orderColumns, shape.filter(), entity);
        Map<String, ColumnKind> typed = EntityViewCompiler.viewColumnKinds(c, entity.name());
        List<String> read = metricsRead(entity, shape);
        List<String> carried = new ArrayList<>();
        for (String metric : read) carried.addAll(EntityManifest.MetricJoin.resultColumns(metric));
        String sql = snapshotSql(EntityViewCompiler.viewName(entity.name()), shape, carried, orderColumns, List.of(),
            typed);
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < shape.filter().size(); i++)
                ps.setArray(i + 1, c.createArrayOf("text", 
                    shape.filter().get(i).values().stream().map(ViewFilter::withoutTrailingBlanks).toArray()));
            ps.setFetchSize(FETCH_SIZE);
            try (ResultSet rs = ps.executeQuery()) {
                ResultsRead results = new ResultsRead(read, columns.size());
                Iterator<String[]> rows = new FormattingIterator(new ResultSetRowIterator(rs, columns.size(),
                    read.isEmpty() ? row -> {} : results::of), shape.formatters());
                SnapshotStats stats = writeCsv(shape.headers(), rows, format, sink);
                return new SnapshotStats(stats.rowCount(), stats.byteCount(), stats.sha256Hex(), results.all());
            }
        }
    }

    /**
     * A joined metric the snapshot reads that has no result for {@code tenant} yet (#2288), on the snapshot's connection:
     * its columns would be empty in the file and nothing would say why. The run asks before it writes.
     */
    public static Optional<String> metricWithNoResult(Connection c, long tenant, List<String> metricsRead) {
        return metricsRead.stream().filter(m -> MetricReader.joinedInSnapshot(c, tenant, m).computing()).findFirst();
    }

    /**
     * The joined metrics a snapshot reads (#2288): each whose columns it writes or filters on. Its rows carry the result
     * they were read from, read in the same statement: what the run records, so a file written from a metric's values
     * says which result it wrote.
     */
    public static List<String> metricsRead(EntityManifest entity, SnapshotShape shape) {
        Set<String> written = new HashSet<>(shape.columns());
        for (ExportManifest.Filter f : shape.filter()) written.add(f.column());
        Set<String> touched = entity.withFormulaOperands(written);   // a formula reads the metrics its operands come from
        return entity.metricJoins().stream().filter(j -> j.map().values().stream().anyMatch(touched::contains))
            .map(EntityManifest.MetricJoin::metric).toList();
    }

    /**
     * The results a snapshot's rows were read from, per metric read: a row's three result columns after its written
     * ones. The view joins one current result per metric, so one statement reads one: the first row says it.
     */
    private static final class ResultsRead {
        private final List<String> metrics;
        private final int width;
        private List<MetricRead> all;

        ResultsRead(List<String> metrics, int width) {
            this.metrics = metrics;
            this.width = width;
        }

        void of(ResultSet rs) {
            if (all != null) return;
            all = new ArrayList<>();
            try {
                for (int k = 0; k < metrics.size(); k++) {
                    int at = width + 3 * k + 1;
                    long generation = rs.getLong(at);
                    if (!rs.wasNull())
                        all.add(new MetricRead(metrics.get(k), generation, rs.getInt(at + 1), Jdbc.instant(rs, at + 2)));
                }
            } catch (SQLException e) {
                throw new RuntimeException(Jdbc.failureText("EntitySnapshotStreamer.metricsRead", e), e);
            }
        }

        List<MetricRead> all() {
            return all == null ? List.of() : List.copyOf(all);
        }
    }

    /**
     * {@code SELECT} the projected columns of {@code shape} from {@code connector.v_<entity>}, each it converts in its
     * receiver's unit under its own name (#2508) — the filter and the order read the column as it is, the order by its
     * relation's name, which the output's same name would otherwise shadow — ordered by
     * {@code orderColumns} then the remaining {@code columns} as tiebreak — one {@code NULLS LAST}
     * term per column, a text one {@code COLLATE "C"}; a date or a timestamp column (#1325) or a number
     * (#1338) orders by its value, a collation being text's alone — PostgreSQL refuses one on a number. See the design doc's "Column projection & the
     * deterministic ORDER BY" section for why a single term per column is correct here.
     */
    static String snapshotSql(String relation, SnapshotShape shape, List<String> carried, List<String> orderColumns,
                              List<String> tiebreak, Map<String, ColumnKind> typed) {
        List<String> columns = shape.columns();
        List<ExportManifest.Filter> filter = shape.filter();
        StringBuilder sql = new StringBuilder("SELECT ");
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) sql.append(", ");
            String column = quoteIdent(columns.get(i));
            Conversion c = shape.conversions().get(columns.get(i));
            sql.append(c == null ? column : UnitSql.fixed(column, c) + " AS " + column);
        }
        // read beside the written columns, never written: what the rows were read from (#2288)
        for (String c : carried) sql.append(", ").append(quoteIdent(c));
        sql.append(" FROM ").append(relation);

        // spec.filter (#1090): one bound text[] per entry, AND-ed; an equals is a one-value list.
        // A NULL never matches, as in the manifest's own wording. Dates against a date or timestamp
        // column are equal as instants, as in a view (#1310, #1325); numbers against a number column are
        // equal by value, 7 being 7.0 (#1338); anything else is the text, but for the blanks a CHAR column adds at its
        // end (#2867).
        for (int i = 0; i < filter.size(); i++) {
            ExportManifest.Filter f = filter.get(i);
            ColumnKind kind = typed.getOrDefault(f.column(), ColumnKind.TEXT);
            boolean instants = kind.temporal() && f.values().stream().allMatch(ViewFilter::isTemporal);
            boolean numbers = kind.number() && f.values().stream().allMatch(ViewFilter::equalsAsNumber);
            String column = quoteIdent(f.column());
            sql.append(i == 0 ? " WHERE " : " AND ").append(instants ? column + "::timestamptz = ANY(?::timestamptz[])"
                : numbers ? column + "::numeric = ANY(?::numeric[])" : "rtrim(" + column + "::text) = ANY(?::text[])");
        }

        // #2242: a metric's keys come after the declared order and before the other columns. A key is unique per
        // point, so no two rows tie; it need not be exported to order by it.
        List<String> orderAll = new ArrayList<>(orderColumns);
        for (String col : tiebreak) if (!orderAll.contains(col)) orderAll.add(col);
        for (String col : columns) if (!orderAll.contains(col)) orderAll.add(col);

        sql.append(" ORDER BY ");
        for (int i = 0; i < orderAll.size(); i++) {
            if (i > 0) sql.append(", ");
            String col = orderAll.get(i);
            String read = shape.conversions().containsKey(col) ? relation + "." + quoteIdent(col) : quoteIdent(col);
            sql.append(read).append(typed.containsKey(col) ? "" : " COLLATE \"C\"").append(" NULLS LAST");
        }
        return sql.toString();
    }

    /** The rows of {@code rs}, {@code width} columns each, as the file shows them: each through its formatter. */
    static Iterator<String[]> formatted(ResultSet rs, int width, List<ColumnFormatter> formatters) {
        return new FormattingIterator(new ResultSetRowIterator(rs, width, row -> {}), formatters);
    }

    /**
     * Encodes {@code rows} (each already read as one String per {@code header} column, SQL NULL
     * as Java {@code null}) as CSV in {@code format} into {@code sink}: never closes it, only
     * flushes. Counts rows and emitted bytes and computes SHA-256 over exactly those bytes in one
     * pass, the BOM first when {@code format} declares one (#2379), even before no record at all.
     */
    static SnapshotStats writeCsv(List<String> header, Iterator<String[]> rows, ExportManifest.Format format,
                           OutputStream sink) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }

        CountingOutputStream counting = new CountingOutputStream(sink);
        DigestOutputStream digested = new DigestOutputStream(counting, digest);
        Writer writer = new OutputStreamWriter(digested, StandardCharsets.UTF_8);
        // Before the header: the BOM is the file's first bytes, counted and digested with the rest.
        if (format.bom()) writer.write('\uFEFF');

        CSVFormat.Builder builder = CSVFormat.DEFAULT.builder().setDelimiter(format.delimiter());
        if (format.header()) builder.setHeader(header.toArray(new String[0]));
        CSVFormat csv = builder
            .setQuoteMode(QuoteMode.ALL_NON_NULL)
            .build();

        long rowCount = 0;
        CSVPrinter printer = new CSVPrinter(writer, csv);
        while (rows.hasNext()) {
            printer.printRecord((Object[]) rows.next());
            rowCount++;
        }
        printer.flush(); // never printer.close() — see design doc: close() always closes `sink`

        return new SnapshotStats(rowCount, counting.count(), HexFormat.of().formatHex(digest.digest()));
    }

    /**
     * A byte counter that writes straight to the wrapped stream instead of delegating through
     * {@link FilterOutputStream}'s default {@code write(byte[],int,int)} (which loops through
     * {@code write(int)}) — that default would double-count every byte if this override both
     * incremented {@code count} and called {@code super.write(...)}. See the design doc.
     */
    private static final class CountingOutputStream extends FilterOutputStream {
        private long count;

        CountingOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len); // NOT super.write(...) — see class javadoc
            count += len;
        }

        long count() {
            return count;
        }
    }

    /** Applies each column's compiled formatter to its non-null cells; SQL NULL stays NULL. */
    private record FormattingIterator(Iterator<String[]> rows, List<ColumnFormatter> formatters)
            implements Iterator<String[]> {

        @Override
        public boolean hasNext() {
            return rows.hasNext();
        }

        @Override
        public String[] next() {
            String[] row = rows.next();
            for (int i = 0; i < row.length; i++)
                if (row[i] != null) row[i] = formatters.get(i).format(row[i]);
            return row;
        }
    }

    /** Adapts a {@code ResultSet} to {@code Iterator<String[]>} via {@code getString}: a canonical column
     *  is text in the view, or a date or a number whose text is the one every read shows (#1325, #1338). */
    private static final class ResultSetRowIterator implements Iterator<String[]> {
        private final ResultSet rs;
        private final int columnCount;
        private final Consumer<ResultSet> beside;
        private Boolean hasNextCache;

        /** {@code beside} reads what the row carries beyond its written columns, once per row. */
        ResultSetRowIterator(ResultSet rs, int columnCount, Consumer<ResultSet> beside) {
            this.rs = rs;
            this.columnCount = columnCount;
            this.beside = beside;
        }

        @Override
        public boolean hasNext() {
            if (hasNextCache == null) {
                try {
                    hasNextCache = rs.next();
                } catch (SQLException e) {
                    throw new RuntimeException(Jdbc.failureText("EntitySnapshotStreamer.hasNext", e), e);
                }
            }
            return hasNextCache;
        }

        @Override
        public String[] next() {
            if (!hasNext()) throw new NoSuchElementException();
            hasNextCache = null;
            try {
                String[] row = new String[columnCount];
                for (int i = 0; i < columnCount; i++) row[i] = rs.getString(i + 1);
                beside.accept(rs);
                return row;
            } catch (SQLException e) {
                throw new RuntimeException(Jdbc.failureText("EntitySnapshotStreamer.next", e), e);
            }
        }
    }
}

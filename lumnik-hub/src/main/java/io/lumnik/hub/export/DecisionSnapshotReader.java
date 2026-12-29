package io.lumnik.hub.export;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamWriteFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.event.DecisionOutbox;
import io.lumnik.hub.export.MetricSnapshotReader.Bounded;
import io.lumnik.hub.export.run.ExportFailureCode;
import io.lumnik.hub.export.run.ExportRunFailure;
import io.lumnik.hub.process.ProcessConsumer;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * The open decisions of a scope, from the Processes an Export lists, read and rendered as one CSV file (#2294). One
 * statement reads them: a decision is read by its source and by the scopes it was born with, never by the Processes
 * as they stand now, and an acked one is left out by the inbox's own ack pairing ({@link DecisionOutbox}). The order is
 * {@code occurred_at}, then the decision's id: total, so the same open decisions always render the same bytes. The
 * file is held in memory, as a metric's is, to be compared with the last file delivered before any byte leaves. No
 * open decision is a header-only file.
 */
@ApplicationScoped
public class DecisionSnapshotReader {

    private static final Logger LOG = Logger.getLogger(DecisionSnapshotReader.class);

    /** The file's bytes, and their counts and SHA-256. */
    public record DecisionSnapshot(byte[] bytes, SnapshotStats stats) {}

    /**
     * Evidence as canonical JSON: keys by name at every depth, numbers as jsonb wrote them (590.00 stays), no spaces.
     * Numbers, strings and names as long as jsonb holds them; the nesting stays at the reader's default, since each
     * level is a frame of the worker's stack. Its own rules, not {@code Mappers}' (#2498): it writes the same bytes on
     * Jackson 2 and 3 (measured).
     */
    private static final ObjectMapper CANONICAL = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                .maxNumberLength(Integer.MAX_VALUE)
                .maxStringLength(Integer.MAX_VALUE)
                .maxNameLength(Integer.MAX_VALUE)
                .build())
            .build())
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
        .build();

    /**
     * Binds: whether the file writes the evidence, tenant, scope, the sources. Columns in {@link DecisionColumns#ALL}'s
     * order, the source for the process. Evidence the file does not write is never read.
     */
    static final String SQL = "SELECT d.id, d.occurred_at, d.source, "
        + "CASE WHEN jsonb_typeof(d.payload->'band') = 'object' THEN d.payload->'band'->>'name' END, "
        + "d.entity_key, d.payload->>'message', CASE WHEN ?::boolean THEN (d.payload->'evidence')::text END "
        + "FROM core.event_outbox d "
        + "WHERE d.tenant_id = ? AND d.event_type LIKE '" + DecisionOutbox.DECISION_PREFIX + "%' "
        + "AND d.visible_scopes @> ARRAY[?::text] AND d.source = ANY(?::text[]) "
        + "AND NOT EXISTS (" + DecisionOutbox.ackMatch("d") + ") "
        + "ORDER BY d.occurred_at, d.id";

    private static final String QUERY_CANCELED = "57014";

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /**
     * The open decisions of {@code tenant} born in {@code scope}, from the Processes named {@code processes}, rendered
     * as {@code columns} (names of {@link DecisionColumns#ALL}, in the order the file writes them). The read takes at
     * most {@code timeoutSeconds}, as a whole: the export's own budget, since a portfolio grows until people ack.
     */
    public DecisionSnapshot read(long tenant, String scope, List<String> processes, List<String> columns,
                                 ExportManifest.Format format, int timeoutSeconds) {
        return read(tenant, scope, processes, columns, format, Duration.ofSeconds(timeoutSeconds));
    }

    /**
     * {@link #read(long, String, List, List, ExportManifest.Format, int)} within {@code budget}: {@code statement_timeout}
     * guards each fetch of the cursor, the deadline the whole read. Whichever stops it, the failure is {@link #tooLong}.
     */
    DecisionSnapshot read(long tenant, String scope, List<String> processes, List<String> columns,
                          ExportManifest.Format format, Duration budget) {
        long deadline = System.nanoTime() + budget.toNanos();
        int[] picked = columns.stream().mapToInt(DecisionColumns.ALL::indexOf).toArray();
        List<String> sources = processes.stream().map(p -> ProcessConsumer.TARGET_PREFIX + p).toList();
        try {
            return Jdbc.transaction(adminDs, "DecisionSnapshotReader.read", (Jdbc.TxFunction<DecisionSnapshot>) c -> {
                // never 0 ms: statement_timeout = 0 switches the guard off
                Jdbc.update(c, "DecisionSnapshotReader.timeout", "SET LOCAL statement_timeout = '"
                    + Math.max(1, budget.toMillis()) + "ms'", ps -> {});
                Bounded out = new Bounded("the file of the decisions of scope " + scope);
                SnapshotStats stats;
                try (PreparedStatement ps = c.prepareStatement(SQL)) {
                    ps.setBoolean(1, columns.contains(DecisionColumns.EVIDENCE));
                    ps.setLong(2, tenant);
                    ps.setString(3, scope);
                    Jdbc.textArray(ps, 4, sources);
                    // a cursor, as the other readers: the 64 MiB cap stops the read, never a whole result held first
                    ps.setFetchSize(EntitySnapshotStreamer.FETCH_SIZE);
                    try (ResultSet rs = ps.executeQuery()) {
                        stats = EntitySnapshotStreamer.writeCsv(columns, new Rows(rs, picked, scope, deadline), format,
                            out);
                    }
                }
                return new DecisionSnapshot(out.toByteArray(), stats);
            });
        } catch (RuntimeException e) {
            // a cancel before the deadline is somebody else's, not the budget's
            if (QUERY_CANCELED.equals(Jdbc.sqlStateOf(e)) && past(deadline)) throw tooLong(scope, e);
            throw e;
        }
    }

    private static boolean past(long deadline) {
        return System.nanoTime() - deadline > 0;
    }

    private static ExportRunFailure tooLong(String scope, Throwable cause) {
        return new ExportRunFailure(ExportFailureCode.GENERATION, "reading the open decisions of scope " + scope
            + " took longer than lumnik.export.snapshot.timeout-seconds allows: no file was written", cause);
    }

    /** {@code json} with its object keys sorted by name at every depth; null when there is no evidence. */
    static String canonical(String json) {
        if (json == null) return null;
        try {
            Object tree = CANONICAL.readValue(json, Object.class);
            return tree == null ? null : CANONICAL.writeValueAsString(tree);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * {@link #canonical} for decision {@code id}. A value jsonb holds but the hub's JSON reader still refuses (nested
     * deeper than it reads, say) is written as jsonb stores it: the same value gives the same bytes, and one decision
     * never blocks the file.
     */
    private static String evidence(long id, String json) {
        try {
            return canonical(json);
        } catch (UncheckedIOException e) {
            LOG.warnf("the evidence of decision %d is beyond what the hub reads as JSON: it is written as stored", id);
            return json;
        }
    }

    /** Each row of {@code rs} as the file shows it: every value of {@link DecisionColumns#ALL}, then the picked ones. */
    private static final class Rows implements Iterator<String[]> {
        private final ResultSet rs;
        private final int[] picked;
        private final String scope;
        private final long deadline;
        private Boolean ahead;

        Rows(ResultSet rs, int[] picked, String scope, long deadline) {
            this.rs = rs;
            this.picked = picked;
            this.scope = scope;
            this.deadline = deadline;
        }

        @Override
        public boolean hasNext() {
            if (ahead == null) {
                // before each row, so before each fetch: statement_timeout times a fetch, never the read as a whole
                if (past(deadline)) throw tooLong(scope, null);
                try {
                    ahead = rs.next();
                } catch (SQLException e) {
                    throw new IllegalStateException("reading the decisions failed", e);
                }
            }
            return ahead;
        }

        @Override
        public String[] next() {
            if (!hasNext()) throw new NoSuchElementException();
            ahead = null;
            try {
                long id = rs.getLong(1);
                String[] all = {
                    String.valueOf(id),
                    Jdbc.instant(rs, 2).toString(),
                    rs.getString(3).substring(ProcessConsumer.TARGET_PREFIX.length()),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getString(6),
                    evidence(id, rs.getString(7))};
                String[] row = new String[picked.length];
                for (int i = 0; i < picked.length; i++) row[i] = all[picked[i]];
                return row;
            } catch (SQLException e) {
                throw new IllegalStateException("reading the decisions failed", e);
            }
        }
    }
}

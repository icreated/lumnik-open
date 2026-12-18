package io.lumnik.hub.export;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.export.run.ExportFailureCode;
import io.lumnik.hub.export.run.ExportRunFailure;
import io.lumnik.hub.metric.MetricCompiler;
import io.lumnik.hub.metric.MetricReader;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.view.ViewDataReader;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * One result of a materialised metric, read and rendered for an Export (#2242, spec 2026-12-01 §6): the current
 * generation's id and its rows come from one {@code REPEATABLE READ} snapshot, so a file's name and its rows are one
 * result even when a newer one is published meanwhile. The whole file is rendered in memory before any byte reaches a
 * destination: the run compares it with the last file delivered first. The order is total — {@code spec.order}, then
 * every key of the result, then the other exported columns — so the same points always render the same bytes.
 */
@ApplicationScoped
public class MetricSnapshotReader {

    /** The most bytes one file may have: it is held in memory to be compared before it is sent. */
    public static final int MAX_BYTES = 64 * 1024 * 1024;

    /** One generation, rendered: its id, when it was computed, the file's bytes, and their counts and SHA-256. */
    public record MetricSnapshot(long generation, Instant computedAt, byte[] bytes, SnapshotStats stats) {}

    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;

    /** Test seam: runs on the read's connection before its first query, so before its snapshot. */
    private volatile Jdbc.TxBody beforeRead = c -> {};

    /** Test seam. */
    public void beforeRead(Jdbc.TxBody hook) {
        this.beforeRead = hook;
    }

    /** Test seam: runs on the read's connection between the generation read and the rows read. */
    private volatile Jdbc.TxBody betweenReads = c -> {};

    /** Test seam. A method on purpose: this bean is application-scoped, so a field set from outside lands on its proxy. */
    void betweenReads(Jdbc.TxBody hook) {
        this.betweenReads = hook;
    }

    /**
     * The current generation of {@code metric} for {@code tenant}, rendered in {@code shape} and {@code order}, with
     * {@code keys} (the result's dimensions, then its grain) as the tie-break; empty when there is none. {@code version}
     * is the definition the shape was resolved against: a view compiled from another one — the metric applied after
     * the run read it, a unit it converts from moved (#2508) — fails the run, which delivers nothing.
     */
    public Optional<MetricSnapshot> read(long tenant, String metric, int version, SnapshotShape shape,
                                         List<String> order, List<String> keys, ExportManifest.Format format) {
        String view = MetricCompiler.viewName(metric);
        return Jdbc.transaction(readonlyDs, "MetricSnapshotReader.read", (Jdbc.TxFunction<Optional<MetricSnapshot>>) c -> {
            Jdbc.repeatableRead(c);
            beforeRead.run(c);
            TenantRlsScope.applyToOwnTransaction(c, tenant);
            Jdbc.update(c, "MetricSnapshotReader.timeout", "SET LOCAL statement_timeout = '"
                + ViewDataReader.TIMEOUT_S + "s'", ps -> {});
            MetricReader.lockShared(c, "MetricSnapshotReader.lock", view);
            String comment = Jdbc.queryOne(c, "MetricSnapshotReader.version",
                "SELECT pg_catalog.obj_description(pg_catalog.to_regclass(?), 'pg_class')", ps -> ps.setString(1, view),
                rs -> rs.getString(1)).orElse(null);
            int compiled = MetricReader.version(comment, view);
            if (compiled != version) throw new ExportRunFailure(ExportFailureCode.DEFINITION, "metric " + metric
                + " was applied while this run started: run it again");
            Optional<MetricReader.Generation> generation = MetricReader.currentGeneration(c, tenant, metric, compiled);
            if (generation.isEmpty()) return Optional.empty();
            betweenReads.run(c);
            String sql = EntitySnapshotStreamer.snapshotSql(view, shape, List.of(), order, keys,
                EntityViewCompiler.columnKindsOf(c, view));
            Bounded out = new Bounded("the file of metric " + metric);
            SnapshotStats stats;
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < shape.filter().size(); i++)
                    ps.setArray(i + 1, c.createArrayOf("text", shape.filter().get(i).values().toArray()));
                // a cursor, as the entity path: the 64 MiB cap stops the read, never a whole result held first
                ps.setFetchSize(EntitySnapshotStreamer.FETCH_SIZE);
                try (ResultSet rs = ps.executeQuery()) {
                    stats = EntitySnapshotStreamer.writeCsv(shape.headers(), EntitySnapshotStreamer.formatted(rs,
                        shape.columns().size(), shape.formatters()), format, out);
                }
            } catch (IOException e) {
                throw new IllegalStateException("rendering metric " + metric + " failed", e);
            }
            return Optional.of(new MetricSnapshot(generation.get().id(), generation.get().computedAt(),
                out.toByteArray(), stats));
        });
    }

    /**
     * An in-memory file that refuses to grow past {@link #MAX_BYTES}: a failure of this result, said plainly of
     * {@code file}. The decisions file is held the same way ({@link DecisionSnapshotReader}).
     */
    static final class Bounded extends OutputStream {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final String file;

        /** {@code file}: what the refusal names, as in "the file of metric m". */
        Bounded(String file) {
            this.file = file;
        }

        @Override
        public void write(int b) {
            check(1);
            bytes.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            check(len);
            bytes.write(b, off, len);
        }

        private void check(int more) {
            if ((long) bytes.size() + more > MAX_BYTES)
                throw new ExportRunFailure(ExportFailureCode.GENERATION, file + " would pass 64 MiB");
        }

        byte[] toByteArray() {
            return bytes.toByteArray();
        }
    }
}

package io.lumnik.hub.export;

import java.util.List;

/**
 * Rows/bytes/hash of one completed {@link EntitySnapshotStreamer#stream} call — describes the exact bytes written to the
 * caller's sink, header and every record separator included — and the results of the joined metrics its rows were
 * read from (#2288; empty when it wrote or filtered on no joined column, or kept no row).
 */
public record SnapshotStats(long rowCount, long byteCount, String sha256Hex, List<MetricRead> metricsRead) {

    public SnapshotStats {
        metricsRead = metricsRead == null ? List.of() : List.copyOf(metricsRead);
    }

    public SnapshotStats(long rowCount, long byteCount, String sha256Hex) {
        this(rowCount, byteCount, sha256Hex, List.of());
    }
}

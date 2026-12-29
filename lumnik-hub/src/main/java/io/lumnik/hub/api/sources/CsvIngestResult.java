package io.lumnik.hub.api.sources;

import java.util.List;
import java.util.UUID;

/**
 * Summary returned by {@code POST /api/platform/sources/csv/ingest}. Three counts, never one for another (#2704):
 * {@code rowsRead} of the file, {@code rowsWritten} inserted or changed by this load, {@code tableRows} the tenant's
 * table holds after it. {@code rowsSkipped} were in the table already, or twice in the file.
 */
public record CsvIngestResult(
    UUID   connectorId,
    UUID   endpointId,
    String tableName,
    int    rowsRead,
    int    rowsWritten,
    int    rowsSkipped,
    long   tableRows,
    List<PromoteColumn> promoteColumns,
    List<String>        warnings,
    /** Tags the table is askable under after this ingest (scope first). */
    List<String>        askableScopes,
    /** Whether this build carries the chat door (the seam resolves a sink). */
    boolean             chatAvailable,
    /** True when an existing one-shot connector took this ingest as one more breath. */
    boolean             refreshed,
    /** What each file of a multi-file batch became; empty for one file (#1920). */
    List<FileResult>    files,
    /** The column the rows are known by (#2755); null when they are known by their content. */
    String              key
) {
    /** One file of a batch: its own table, rows and columns. */
    public record FileResult(String sourceFile, String tableName, int rowsRead, int rowsWritten, long tableRows, List<PromoteColumn> promoteColumns,
                             boolean refreshed) {}
    public record PromoteColumn(String name, String type, int inferredFromSamples) {}
}

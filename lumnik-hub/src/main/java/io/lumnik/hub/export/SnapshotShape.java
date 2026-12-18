package io.lumnik.hub.export;

import io.lumnik.common.unit.Conversion;
import io.lumnik.hub.export.format.ColumnFormatter;
import io.lumnik.hub.export.run.ArtifactName;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * What a snapshot reads and how the file shows it (#1090): the canonical {@code columns} read, the
 * {@code headers} written, one compiled {@code formatters} entry per column, and the {@code filter}
 * pushed into the query; {@code conversions}, the columns read into their receiver's unit (#2508), each by its
 * conversion — a column absent is read as it is. The one-shot download is {@link #canonical}: every column as it reads.
 */
public record SnapshotShape(List<String> columns, List<String> headers, List<ColumnFormatter> formatters,
                            List<ExportManifest.Filter> filter, Map<String, Conversion> conversions) {

    /** The three per-column lists are read by position: they must line up. */
    public SnapshotShape {
        if (headers.size() != columns.size() || formatters.size() != columns.size())
            throw new IllegalArgumentException("headers and formatters must have one entry per column");
        conversions = Map.copyOf(conversions);
    }

    /**
     * This shape for one entry run's document (#2233): every {@code spec.filter} value that is exactly
     * {@code ${doc_key}} becomes {@code docKey}, bound like any filter value, never spliced into the query.
     */
    public SnapshotShape bound(String docKey) {
        List<ExportManifest.Filter> bound = filter.stream()
            .map(f -> new ExportManifest.Filter(f.column(),
                f.values().stream().map(v -> v.equals(ArtifactName.DOC_KEY_TOKEN) ? docKey : v).toList()))
            .toList();
        return new SnapshotShape(columns, headers, formatters, bound, conversions);
    }

    public static SnapshotShape canonical(List<String> columns) {
        return new SnapshotShape(columns, columns,
            Collections.nCopies(columns.size(), ColumnFormatter.IDENTITY), List.of(), Map.of());
    }

    /** {@code manifest}'s shape, each column of {@code conversions} read into its receiver's unit (#2508). */
    public static SnapshotShape of(ExportManifest manifest, List<ColumnFormatter> formatters,
                                   Map<String, Conversion> conversions) {
        return new SnapshotShape(manifest.columns(),
            manifest.output().stream().map(ExportManifest.Column::header).toList(), formatters, manifest.filter(),
            conversions);
    }
}

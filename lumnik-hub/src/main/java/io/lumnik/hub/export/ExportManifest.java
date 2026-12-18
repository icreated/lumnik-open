package io.lumnik.hub.export;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/**
 * A parsed kind:Export manifest — the tenant-bound delivery contract over one canonical entity.
 *
 * @param order the declared, business-meaningful sort — and <b>not, on its own, a total order</b>.
 *     The execution contract frozen by #676 for whichever ticket writes the actual query
 *     (#677/#680) to implement unchanged: {@code ORDER BY} these columns, in declared order,
 *     <b>then</b> every remaining projected column from {@code columns} in its declared order as a
 *     deterministic tiebreak, with {@code NULLS LAST} throughout. Two rows still identical after
 *     every projected column has been used as a sort key are byte-identical in the output, so
 *     their relative order is genuinely irrelevant. Without the tiebreak, {@code order: [city]}
 *     lets two rows sharing a city swap between runs, which breaks the epic's invariant that a
 *     retry over unchanged data generates identical CSV bytes.
 *     <p>One caveat the rule leans on and does not settle: "byte-identical" only follows from a
 *     deterministic text comparison. Under a non-deterministic collation two distinct byte
 *     sequences can compare equal for {@code ORDER BY} and still land either way round, so the
 *     executing ticket must either force a deterministic comparison (a {@code C} collation on the
 *     relevant expressions) or document why the default collation suffices for the columns in
 *     play — adding every column to {@code ORDER BY} does not solve it by itself.
 */
public record ExportManifest(
    String name,
    String scope,
    Source source,
    List<String> order,
    Format format,
    Destination destination,
    String mode,
    String schedule,
    List<Column> output,
    List<Filter> filter,
    On on,
    String onMetric
) {

    /**
     * {@code spec.source}: an entity's rows, a materialised metric's newest result (#2242), or the open decisions of
     * the listed Processes in the Export's scope (#2294).
     */
    public sealed interface Source permits Source.Entity, Source.Metric, Source.Decisions {
        record Entity(String name) implements Source {}

        record Metric(String name) implements Source {}

        record Decisions(List<String> processes) implements Source {
            public Decisions {
                processes = List.copyOf(processes);
            }
        }
    }

    /** The source entity's name; null for an Export of a metric or of decisions. */
    public String entity() {
        return source instanceof Source.Entity e ? e.name() : null;
    }

    /** The source metric's name; null for an Export of an entity or of decisions. */
    public String metric() {
        return source instanceof Source.Metric m ? m.name() : null;
    }

    /** The Processes whose open decisions the Export sends, in declared order; null for any other source. */
    public List<String> decisions() {
        return source instanceof Source.Decisions d ? d.processes() : null;
    }

    /**
     * {@code spec.on} (#2233): the Workflow entry this Export delivers on, one file per document that enters it; null
     * for an Export run by hand or on {@code spec.schedule}, which it excludes, and for an Export of a metric, whose
     * subscription to {@code metric.published} is {@code onMetric} (#2243): the metric named in {@code spec.on.metric},
     * always {@code spec.source.metric}.
     */
    public record On(String workflow, String entry) {

        /** How {@code lm export list} and the refusals name it: {@code loading/ready-to-ship}. */
        public String label() {
            return workflow + "/" + entry;
        }
    }

    /** The canonical columns read, in file order: each {@link Column}'s {@code name}. */
    public List<String> columns() {
        return output.stream().map(Column::name).toList();
    }

    /**
     * One exported column as the file shows it (#1090): {@code name} is the canonical column,
     * {@code header} its {@code as} or else its name, and
     * {@code format} the declared steps, empty when none. The steps are carried raw; the
     * {@code ColumnFormatterRegistry} compiles them — the parser has no beans. {@code unit} is its receiver's unit
     * (#2508), as written, null when it declares none: the column is then delivered in the unit it holds.
     */
    public record Column(String name, String header, List<FormatStep> format, String unit) {

        /** A column delivered in the unit it holds. */
        public Column(String name, String header, List<FormatStep> format) {
            this(name, header, format, null);
        }
    }

    /** One {@code - <kind>: {params}} entry of a column's {@code format} list. */
    public record FormatStep(String kind, JsonNode params) {}

    /** One {@code spec.filter} entry: {@code column} equals one of {@code values} (equals = one value). */
    public record Filter(String column, List<String> values) {}

    /**
     * {@code spec.format}. {@code encoding} is the manifest's literal, {@link #UTF_8} or {@link #UTF_8_BOM}, never a
     * charset name: the file is always UTF-8, and {@link #bom()} says whether a BOM starts it.
     */
    public record Format(String kind, char delimiter, String encoding, boolean header) {

        /** UTF-8, no BOM: the default. */
        public static final String UTF_8 = "UTF-8";

        /** #2379: UTF-8 after a BOM, so Excel on Windows reads a double-clicked file as UTF-8. */
        public static final String UTF_8_BOM = "UTF-8-BOM";

        /** What an absent spec.format field means, and the one-shot download door's shape. */
        public static final Format DEFAULT = new Format("csv", ',', UTF_8, true);

        /** Whether the file starts with a BOM: its declared encoding says so. */
        public boolean bom() {
            return UTF_8_BOM.equals(encoding);
        }
    }

    public sealed interface Destination permits Destination.Sftp, Destination.S3 {
        String kind();

        record Sftp(String host, int port, String user, String path, String keyEnv,
                     String passwordEnv, String hostKeyFingerprint) implements Destination {
            @Override public String kind() { return "sftp"; }
        }

        record S3(String bucket, String prefix, String region, String endpoint, String filename,
                   String accessKeyEnv, String secretKeyEnv) implements Destination {
            @Override public String kind() { return "s3"; }
        }
    }
}

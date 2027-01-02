package io.lumnik.hub.validator.csv;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.connector.csv.CsvFileConnectorType;
import io.lumnik.hub.connector.csv.CsvFileReader;
import io.lumnik.hub.connector.csv.CsvFullRefresh;
import io.lumnik.hub.connector.delivery.Expects;
import io.lumnik.hub.connector.naming.Identifiers;
import io.lumnik.hub.connector.registry.ConnectorTypeId;
import io.lumnik.hub.connector.transport.AfterProcessAction;
import io.lumnik.hub.connector.transport.LocalTransportRules;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.lumnik.hub.validator.ConfigDef;
import io.lumnik.hub.json.JsonNodes;
import io.lumnik.hub.validator.ConfigDef.Importance;
import io.lumnik.hub.validator.ConfigDef.Type;
import io.lumnik.hub.validator.ConnectorValidator;
import io.lumnik.hub.validator.ValidationError;
import io.lumnik.hub.validator.ValidationError.Severity;
import io.lumnik.hub.validator.common.CronField;
import io.lumnik.hub.validator.common.MappingBlockValidator;
import io.lumnik.hub.validator.common.TargetBlockValidator;
import io.lumnik.hub.validator.common.WindowField;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

@ApplicationScoped
@ConnectorTypeId("csv-file")
public class CsvFileConnectorValidator implements ConnectorValidator {

    private static final String TARGET = "target";

    @Inject MappingBlockValidator mappings;

    @Override public String kind() { return "csv-file"; }

    @Override
    public ConfigDef configDef() {
        return new ConfigDef()
            .requireNested("transport", Importance.HIGH, "Transport block",
                TransportBlockValidator.configDef())
            // Optional, for target's reason. Every parser key either carries a default or is needed
            // only in a case the defaults rule out: delimiter and encoding are sniffed per file when
            // absent, has_header and bom_strip default true, null_values is seeded — and `columns`,
            // the one key with no default, is required solely when has_header is false, which its own
            // default of true excludes. So the block could only ever be written to say nothing (#543).
            .optionalNested("parser", Importance.HIGH, "CSV parser config",
                ParserBlockValidator.configDef())
            .optional("schedule", Type.STRING, Importance.MEDIUM,
                "Cron expression for recurring ingestion", null)
            .requireEnum("after_process", Importance.MEDIUM,
                "What to do after a file is processed",
                "archive", "delete", "move", "none")
            .optional("archive_path", Type.STRING, Importance.LOW,
                "Destination for `move` action", null)
                .requiredWhen("after_process", "move")
                .hint("Set archive_path: /path/to/archive/")
            // Two keys the root of a csv spec really carries, declared so closing does not accuse
            // them. `mapping` is consumed by CsvFileConnectorType.buildSpec (and shipped manifests carry it); its
            // keys and hooks are MappingBlockValidator's to check.
            // `window` is read by the SHARED apply preamble (ApplyUpsert); declared and checked
            // through WindowField, which owns both wordings for all four connector types.
            .optional("mapping", Type.NESTED, Importance.MEDIUM,
                "Dataset/row/cell transformer hooks — see the transformers page", null)
            .optional("window", Type.STRING, Importance.MEDIUM, WindowField.DOC, null)
            // #1195: one local file is the table, and a run that read it whole removes what it no
            // longer holds — at most this share of the table, unless lifted.
            .optionalNested("refresh", Importance.MEDIUM,
                "Full refresh of one file (one local file, or one sftp file declared a snapshot): the removal guard",
                new ConfigDef().optionalCustom("max_removed", Type.STRING, Importance.MEDIUM,
                    "Largest share of the table one run may remove: a percentage (30% by default), or off",
                    CsvFullRefresh::maxRemovedProblem)
                    // #2270: a remote file is a drop folder unless the manifest says each version is the whole state.
                    .optional("snapshot", Type.BOOLEAN, Importance.MEDIUM,
                        "The one sftp file is the source's whole state: a run removes the rows it no longer holds",
                        null).closed())
            // #2274: when a delivery is expected — a missing file opens one decision.freshness decision per streak.
            .optionalNested("expects", Importance.MEDIUM,
                "When a delivery is expected: a missing file opens one decision (decision.freshness.<connector>)",
                new ConfigDef()
                    .requireCustom("every", Type.STRING, Importance.HIGH, "How often a file is expected: day",
                        Expects::whyNotEvery)
                    .requireCustom("by", Type.STRING, Importance.HIGH,
                        "The deadline, HH:MM in zone: a file written at or before it is on time", Expects::whyNotBy)
                    .optionalCustom("zone", Type.STRING, Importance.MEDIUM, "IANA time zone of by (UTC by default)",
                        Expects::whyNotZone)
                    .optionalCustom("on", Type.LIST, Importance.MEDIUM,
                        "The days a file is expected, among mon..sun (every day by default)", Expects::whyNotOn)
                    .optionalCustom("message", Type.STRING, Importance.MEDIUM,
                        "The sentence a missed delivery says, with " + Expects.MESSAGE_NAMES + " (English by default)",
                        Expects::whyNotMessage)
                    .closed())
            // Optional: its only key (`indexes`) is optional too, so requiring the block made every
            // csv manifest carry an empty `target: {}` that the runtime reads nothing from (#543).
            .optionalNested(TARGET, Importance.HIGH, "Target persistence",
                TargetBlockValidator.configDef())
            .closed();
    }

    /** #2893: a csv connector's table is named after it; one PostgreSQL cuts was created, then never found again by a run. */
    @Override
    public List<ValidationError> validateName(String name) {
        return tableProblem(name).map(why -> List.of(new ValidationError("metadata.name", Severity.ERROR, why,
            List.of("Give the connector a shorter name")))).orElse(List.of());
    }

    /** Why a connector of this name could not write its table; empty when it could. */
    public static Optional<String> tableProblem(String name) {
        return SqlIdentifiers.cutHubTable(Identifiers.slug(name, "table"));
    }

    /**
     * The cross-field catalogue. Each rule below is independent and self-contained — this method's
     * job is to name them in order, not to hold them. (S3776: the complexity was never tangled, it
     * was a list; extracted so the list reads as one.)
     */
    @Override
    public List<ValidationError> validateCrossField(JsonNode spec, Supplier<Vocabulary> units) {
        JsonNode tr = spec.path("transport");
        String tKind = tr.path("kind").asText();
        String afterProc = spec.path("after_process").asText();

        List<ValidationError> errs = new ArrayList<>();
        errs.addAll(localCannotRelocate(tKind, afterProc));
        errs.addAll(ArchiveUnderTheSource.refused(spec));
        errs.addAll(localPathForm(tr));
        errs.addAll(linesConflicts(spec));
        errs.addAll(skipLeadingNeedsDeclaredColumns(spec));
        errs.addAll(escapeConflicts(spec));
        errs.addAll(optionalColumnsNeedAHeader(spec));
        errs.addAll(columnsDeclaredTwice(spec));
        errs.addAll(scheduleCronIsValid(spec));
        WindowField.check(spec.path("window"), errs);
        errs.addAll(aggregatorRefused(spec));
        errs.addAll(refreshWithoutAState(spec));
        errs.addAll(snapshotIsOneFileLeftInPlace(spec));
        errs.addAll(mappings.validate(spec.path("mapping"), "spec.mapping", units));
        errs.addAll(mappings.columnsThatDoNotExist(spec.path("mapping"), "spec.mapping",
            sourceColumns(spec.path("parser")), indexReaders(spec)));
        return errs;
    }

    /** The target's indexes read the row the mapping ends with: path → column. */
    private static Map<String, String> indexReaders(JsonNode spec) {
        Map<String, String> readers = new LinkedHashMap<>();
        JsonNode indexes = spec.path(TARGET).path("indexes");
        if (!indexes.isArray()) return readers;   // another shape is TargetBlockValidator's refusal, not a crash here
        for (int i = 0; i < indexes.size(); i++) {
            JsonNode indexed = indexes.get(i).path("columns");
            if (!indexed.isArray()) continue;                   // TargetBlockValidator's refusal, as above
            for (int j = 0; j < indexed.size(); j++) {
                readers.put("spec.target.indexes[" + i + "].columns[" + j + "]", indexed.get(j).asText());
            }
        }
        return readers;
    }

    /**
     * {@code refresh} only means something where the source is a state: one local file. A glob is a
     * drop folder and a remote transport keeps a watermark over the files it took — both only ever
     * add rows, so the block would be read by nothing. A warning, not a refusal: the manifest is not
     * wrong, it says something this source cannot do.
     */
    private static List<ValidationError> refreshWithoutAState(JsonNode spec) {
        if (spec.path("refresh").isMissingNode()) return List.of();
        JsonNode tr = spec.path("transport");
        // The runtime's default for an absent kind (resolveTransport), so the two never disagree.
        // A declared snapshot that is not one file is snapshotIsOneFileLeftInPlace's refusal, not a warning here.
        if (declaresSnapshot(spec)
            || CsvFullRefresh.isOneLocalFile(tr.path("kind").asText("local"), tr.path("path").asText(""))) {
            return List.of();
        }
        return List.of(new ValidationError("spec.refresh", Severity.WARNING,
            "refresh is read only for one local file, or one sftp file declared refresh.snapshot: true "
                + "(a path without * or ?): this source is a drop folder and never removes rows, so the block does "
                + "nothing here",
            List.of("Remove the refresh block, point transport.path at the one file that holds the table, or "
                + "declare an sftp file refresh.snapshot: true")));
    }

    /**
     * The local scheduled reader (row-level glob cursor) has no per-file completion tracking:
     * archive/delete/move never execute there — files would silently stay in place. Remote
     * transports honor it; support waits for a per-file local cursor.
     */
    private static List<ValidationError> localCannotRelocate(String tKind, String afterProc) {
        if (!"local".equals(tKind) || !List.of("archive", "delete", "move").contains(afterProc)) {
            return List.of();
        }
        return List.of(new ValidationError("spec.after_process", Severity.ERROR,
            "after_process: " + afterProc + " is not executed on local connector runs — "
                + "files stay in place (sftp and s3 connectors honor it)",
            List.of("Set after_process: none for a local connector, "
                + "or move the files with an sftp/s3 transport")));
    }

    /**
     * #2270: a snapshot is the source's whole state — one sftp file, which the next export overwrites where it is. A
     * glob cannot be one state, an s3 source reads every object under its prefix, and a file moved or deleted after
     * the read leaves the next run nothing to compare.
     */
    private static List<ValidationError> snapshotIsOneFileLeftInPlace(JsonNode spec) {
        if (!declaresSnapshot(spec)) return List.of();
        JsonNode tr = spec.path("transport");
        String kind = tr.path("kind").asText("local");
        List<ValidationError> errs = new ArrayList<>();
        if (!CsvFullRefresh.isOneFile(tr.path("path").asText(""))) {
            errs.add(new ValidationError("spec.transport.path", Severity.ERROR,
                "refresh.snapshot reads one file: transport.path names it, without * or ?",
                List.of("Point transport.path at the one file the source rewrites, or remove refresh.snapshot")));
        }
        if (!"local".equals(kind) && !CsvFullRefresh.SNAPSHOT_TRANSPORT.equals(kind)) {
            errs.add(new ValidationError("spec.refresh.snapshot", Severity.ERROR,
                "refresh.snapshot is read from one sftp file: a " + kind + " source lists every object under its "
                    + "prefix, never one file",
                List.of("Use an sftp transport for a snapshot, or remove refresh.snapshot")));
        }
        String afterProc = spec.path("after_process").asText();
        if (!"local".equals(kind) && AfterProcessAction.parse(afterProc) != AfterProcessAction.LEAVE) {
            errs.add(new ValidationError("spec.after_process", Severity.ERROR,
                "refresh.snapshot leaves the file where it is: after_process " + afterProc
                    + " would take away the state the next run compares against",
                List.of("Set after_process: none, or remove refresh.snapshot")));
        }
        return errs;
    }

    /** {@code refresh.snapshot: true}, as {@code CsvFullRefresh.snapshot} reads it at run time. */
    private static boolean declaresSnapshot(JsonNode spec) {
        return spec.path("refresh").path("snapshot").asBoolean(false);
    }


    /**
     * #2001: a local path is relative to its tenant's folder of the hub's local root, so an absolute one — or one that is
     * not a path at all — is refused here, at apply, as the run refuses it. Its form only: no root, tenant or disk.
     */
    private static List<ValidationError> localPathForm(JsonNode tr) {
        // An absent kind is the transport block's own refusal (requireEnum): judged once, there.
        if (!tr.has("kind")) return List.of();
        return LocalTransportRules.ofTransport(tr, "spec.transport.path")
            .map(v -> List.of(new ValidationError(v.path(), Severity.ERROR, v.reason(), List.of(v.hint()))))
            .orElse(List.of());
    }

    /**
     * #1415: {@code lines: true} reads one line as one row, one column, unsplit and unquoted — a delimiter, a header
     * or a second column would each say the file is something else.
     */
    private static List<ValidationError> linesConflicts(JsonNode spec) {
        JsonNode parser = spec.path("parser");
        if (!parser.path("lines").asBoolean(false)) {
            // The unit separator is how the reader knows line mode: declared by hand it would switch quoting off.
            return String.valueOf(CsvFileReader.Config.LINES).equals(parser.path("delimiter").asText(null))
                ? List.of(new ValidationError("spec.parser.delimiter", Severity.ERROR,
                    "the unit separator (\\u001F) is reserved for lines: true",
                    List.of("Use lines: true to read one line as one row, or another delimiter")))
                : List.of();
        }
        List<ValidationError> errs = new ArrayList<>();
        if (!JsonNodes.blankOrNull(parser.path("delimiter"))) {
            errs.add(linesRefuses("delimiter", "lines: true splits nothing — a line is one value"));
        }
        if (!JsonNodes.blankOrNull(parser.path("escape"))) {
            errs.add(linesRefuses("escape", "lines: true reads no quotes — there is nothing to escape"));
        }
        if (!JsonNodes.blankOrNull(parser.path("has_header"))) {
            errs.add(linesRefuses("has_header", "lines: true has no header — the first line is data, like every other"));
        }
        if (!JsonNodes.blankOrNull(parser.path("short_rows"))) {
            errs.add(linesRefuses("short_rows", "lines: true gives one value per line — a line is never short"));
        }
        if (parser.path("columns").size() > 1) {
            errs.add(linesRefuses("columns", "lines: true gives one column — name it with columns: [<name>]"));
        }
        return errs;
    }

    /**
     * #1863: {@code short_rows: skip-leading} skips what comes BEFORE the table, and only a headerless table has a
     * "before" the reader can tell from the table: with a header line the first line is the header, whatever it holds.
     * Accepted then ignored is the defect this refuses. {@code lines: true} answers for itself ({@link #linesConflicts}).
     */
    private static List<ValidationError> skipLeadingNeedsDeclaredColumns(JsonNode spec) {
        JsonNode parser = spec.path("parser");
        if (!CsvFileConnectorType.SKIP_LEADING.equals(parser.path("short_rows").asText(null))
            || parser.path("lines").asBoolean(false)
            || (parser.path("has_header").isBoolean() && !parser.path("has_header").asBoolean())) {
            return List.of();
        }
        return List.of(new ValidationError("spec.parser.short_rows", Severity.ERROR,
            "short_rows: skip-leading needs has_header: false — with a header line, the first line is the header",
            List.of("Add parser.has_header: false and parser.columns: [...] in file order, or remove parser.short_rows")));
    }

    /**
     * #2721: {@code optional_columns} answers a header that lacks a column. Without a header line there is none to lack
     * it: the columns are the declared ones, and accepting the key would promise a check that never runs.
     */
    private static List<ValidationError> optionalColumnsNeedAHeader(JsonNode spec) {
        JsonNode parser = spec.path("parser");
        if (!parser.path(CsvFileConnectorType.OPTIONAL_COLUMNS).isArray()
            || !(parser.path("lines").asBoolean(false) || headerless(parser))) {
            return List.of();
        }
        return List.of(new ValidationError("spec.parser." + CsvFileConnectorType.OPTIONAL_COLUMNS, Severity.ERROR,
            "a file read without a header line has no header to lack a column: its columns are the declared ones",
            List.of("Remove parser.optional_columns")));
    }

    /**
     * #1877: the escape character is the third special character of a CSV line, and the tokenizer cannot tell it apart
     * from the quote or the delimiter: one equal to either would be read as that one. {@code lines: true} answers for
     * itself ({@link #linesConflicts}).
     */
    private static List<ValidationError> escapeConflicts(JsonNode spec) {
        JsonNode parser = spec.path("parser");
        String escape = parser.path("escape").asText(null);
        if (parser.path("lines").asBoolean(false) || escape == null || escape.length() != 1) {
            return List.of();
        }
        boolean quote = escape.charAt(0) == '"';
        if (!quote && !escape.equals(parser.path("delimiter").asText(null))) {
            return List.of();
        }
        return List.of(new ValidationError("spec.parser.escape", Severity.ERROR,
            "escape: " + escape + " is the " + (quote ? "quote" : "delimiter") + " — it cannot escape itself",
            List.of("Use another character, usually a backslash: escape: \"\\\\\"", "Or remove spec.parser.escape for a file that doubles its quotes")));
    }

    private static ValidationError linesRefuses(String key, String message) {
        return new ValidationError("spec.parser." + key, Severity.ERROR, message,
            List.of("Remove spec.parser." + key + ", or drop lines: true to read the file as CSV"));
    }

    private static List<ValidationError> scheduleCronIsValid(JsonNode spec) {
        List<ValidationError> errs = new ArrayList<>();
        CronField.check(spec.path("schedule"), errs,
            "Example: schedule: \"0 6 * * *\" (daily at 06:00 UTC)");
        return errs;
    }

    /** #2713: a row holds one value per name, so of two columns under one name, one would be lost. */
    private static List<ValidationError> columnsDeclaredTwice(JsonNode spec) {
        JsonNode parser = spec.path("parser");
        if (!headerless(parser) || !parser.path("columns").isArray()) return List.of();   // read by nothing otherwise
        List<ValidationError> errs = new ArrayList<>();
        Map<String, Integer> places = new HashMap<>();
        for (int i = 0; i < parser.path("columns").size(); i++) {
            JsonNode name = parser.path("columns").get(i);
            if (JsonNodes.blankOrNull(name)) continue;   // the block's own refusal
            Integer first = places.putIfAbsent(name.asText().strip(), i);
            if (first == null) continue;
            errs.add(new ValidationError("spec.parser.columns[" + i + "]", Severity.ERROR,
                "the same name as columns[" + first + "]: one of the two columns would be lost",
                List.of("Give each column of the file its own name")));
        }
        return errs;
    }

    /** The columns a known source hands the mapping, or null when they are only known once the file is read. */
    private static Set<String> sourceColumns(JsonNode parser) {
        if (parser.path("lines").asBoolean(false)) return new HashSet<>(Set.of("line"));
        if (!headerless(parser) || !parser.path("columns").isArray() || parser.path("columns").isEmpty()) return null;
        Set<String> columns = new HashSet<>();
        parser.path("columns").forEach(c -> columns.add(c.asText()));
        return columns;
    }

    /** {@code has_header: false}: the parser names the columns itself, from {@code columns}. */
    private static boolean headerless(JsonNode parser) {
        return parser.path("has_header").isBoolean() && !parser.path("has_header").asBoolean();
    }

    /**
     * Connector runs are chunked transactions with a fresh mapping state per chunk: the
     * aggregator's cross-chunk buffer would be silently dropped at every chunk boundary.
     *
     * <p>Dead knobs (tribunal B1/B2) chunk_size and table_prefix left their ConfigDefs and the
     * blocks are CLOSED (C3) — the generic unknown-key WARNING covers them, no duplicate here.
     */
    private static List<ValidationError> aggregatorRefused(JsonNode spec) {
        return MappingBlockValidator.hookRefused(spec.path("mapping"), "spec.mapping", "row", "aggregator",
            "aggregator is not supported on csv-file connector runs — each chunk "
                + "commits separately, buffered rows would be silently lost at chunk "
                + "boundaries",
            "Pre-aggregate in the source (e.g. a grouped export), or drop the aggregator hook");
    }

}

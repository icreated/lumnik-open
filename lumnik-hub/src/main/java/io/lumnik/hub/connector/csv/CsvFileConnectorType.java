package io.lumnik.hub.connector.csv;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.api.ConnectorType;
import io.lumnik.hub.connector.api.ItemReader;
import io.lumnik.hub.connector.api.ItemWriter;
import io.lumnik.hub.connector.api.types.*;
import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.mapping.MappingEngine;
import io.lumnik.hub.connector.mapping.carry.StaleCarryException;
import io.lumnik.hub.connector.mapping.spec.HookInvocation;
import io.lumnik.hub.connector.mapping.spec.MappingSpec;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.spec.SourceFile;
import io.lumnik.hub.connector.mapping.writer.DynamicTableWriter;
import io.lumnik.hub.connector.mapping.writer.FileOrder;
import io.lumnik.hub.connector.mapping.writer.FolderRun;
import io.lumnik.hub.connector.mapping.writer.RefreshStage;
import io.lumnik.hub.connector.registry.ConnectorTypeId;
import io.lumnik.hub.connector.repository.ConnectorDeadLetterRepository;
import io.lumnik.hub.connector.runtime.CursorPlace;
import io.lumnik.hub.connector.transport.FileDescriptor;
import io.lumnik.hub.connector.transport.FileSource;
import io.lumnik.hub.connector.transport.FileSourceRegistry;
import io.lumnik.hub.connector.transport.LocalFileSource;
import io.lumnik.hub.connector.transport.LocalRoot;
import io.lumnik.hub.connector.transport.LocalRoots;
import io.lumnik.hub.connector.transport.SeekableSource;
import io.lumnik.hub.entity.EntityRegistry;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * CSV file connector. Reads rows from a local file (or glob of files) as
 * {@code Map<String, Object>}.
 *
 * <p>Config keys (YAML):
 * <pre>{@code
 * config:
 *   path: imports/*.csv       # plain path or glob, relative to the tenant's folder of the local root
 *   delimiter: ","            # optional — auto-detected if absent
 *   encoding: UTF-8           # optional — auto-detected if absent
 *   has-header: true
 *   bom-strip: true
 *   null-values: ['', 'NULL', 'null', '#N/A']
 *   chunk-size: 1000
 * }</pre>
 *
 * <p>Cursor format: {@code {"type":"CsvFile","file":"<path>","rowsProcessed":<N>}}
 * On resume, the connector re-opens the current file and skips already-processed rows,
 * then continues with subsequent files in lexical order.
 */
@ConnectorTypeId(CsvFileConnectorType.TYPE_ID)
@ApplicationScoped
public class CsvFileConnectorType implements ConnectorType {

  private static final String LOCAL = "local";

  public static final String TYPE_ID = "csv-file";

  private static final ObjectMapper M = Mappers.writing().build();

  @Inject MappingEngine mappingEngine;
  @Inject FileSourceRegistry fileSourceRegistry;
  /** The one directory a local transport may read (#2001); unset, it reads nothing. */
  @Inject LocalRoots localRoots = new LocalRoots(LocalRoot.of(Optional.empty()));
  @Inject EntityRegistry entities = new EntityRegistry();   // none but the container's own knows an Entity
  @Inject RefreshStage stage;
  @Inject FolderRun folders;
  @Inject @DataSource("admin") AgroalDataSource adminDs;
  @Inject ConnectorDeadLetterRepository deadLetters;

  @Override
  public String id() { return TYPE_ID; }

  @Override
  public WritePerformanceProfile defaultWriteProfile() { return new WritePerformanceProfile.Safe(); }

  @Override
  public Set<TriggerMode> supportedTriggerModes() { return Set.of(TriggerMode.MANUAL, TriggerMode.POLL); }

  // -----------------------------------------------------------------------
  // Static helper — backwards-compatible transport resolution
  // -----------------------------------------------------------------------

  /**
   * Resolves the transport block from connector config, with backwards compatibility:
   * <ul>
   *   <li><b>Modern</b>: {@code { transport: { kind: local|sftp|s3, ... }, ... }}
   *   <li><b>Legacy</b>: {@code { path: "imports/*.csv", ... }} → wrapped as
   *       {@code { kind: local, path: ... }}
   * </ul>
   *
   * @throws ConfigValidationException if neither a {@code transport} block nor a legacy
   *     {@code path} field is present in the config.
   */
  public static Map<String, Object> resolveTransport(Map<String, Object> connectorConfig) {
    Object t = connectorConfig.get("transport");
    if (t instanceof Map<?, ?> m) {
      @SuppressWarnings("unchecked")
      Map<String, Object> result = (Map<String, Object>) m;
      return result;
    }
    String legacyPath = (String) connectorConfig.get("path");
    if (Text.present(legacyPath)) {
      Map<String, Object> defaultTransport = new HashMap<>();
      defaultTransport.put("kind", LOCAL);
      defaultTransport.put("path", legacyPath);
      return defaultTransport;
    }
    throw new ConfigValidationException(
        "csv-file connector config requires either a `transport: {...}` block or a legacy `path` field");
  }

  // -----------------------------------------------------------------------

  @Override
  public void validateConfig(Map<String, Object> config) {
    // Resolve the transport block (modern `transport: {...}` or legacy top-level `path`).
    Map<String, Object> transport = resolveTransport(config);
    Object pathObj = transport.get("path");
    if (!(pathObj instanceof String p) || p.isBlank())
      throw new ConfigValidationException("Missing or blank 'path' in transport config");

    // No local file is looked at here (#2001): a check made without a tenant would read the whole root, and tell a
    // caller whether a file exists in another tenant's folder. The run resolves the path in its tenant's folder.
  }

  /** Where the files are, and which are asked for. */
  private static final List<String> TRANSPORT_PLACE =
      List.of("kind", "host", "port", "user", "path", "endpoint", "bucket", "prefix", "suffix");

  @Override
  public Map<String, Object> place(Map<String, Object> config, String method, String path, UnaryOperator<String> secrets) {
    if (!(config.get("transport") instanceof Map) && !(config.get("path") instanceof String)) return Map.of();
    Map<String, Object> transport = resolveTransport(config);
    Map<String, Object> place = new HashMap<>();
    place.put("name", config.get("name"));   // the hub table, named after the connector: a renamed one writes another
    for (String part : TRANSPORT_PLACE) place.put("transport." + part, transport.get(part));
    return place;
  }

  /**
   * Parser overrides from the connector's {@code parser} block. A {@code null} {@code delimiter} or
   * {@code encoding} means "auto-detect that aspect per file"; {@code hasHeader}/{@code bomStrip}/
   * {@code nullValues}/{@code columns} are always honored (with their defaults).
   */
  record ParserOverrides(Character delimiter, Charset encoding, boolean hasHeader,
                         boolean bomStrip, List<String> nullValues, List<String> columns,
                         boolean skipLeadingShortRows, Character escape, Set<String> optionalColumns) {
    ParserOverrides(Character delimiter, Charset encoding, boolean hasHeader, boolean bomStrip, List<String> nullValues,
                    List<String> columns, boolean skipLeadingShortRows, Character escape) {
      this(delimiter, encoding, hasHeader, bomStrip, nullValues, columns, skipLeadingShortRows, escape, Set.of());
    }

    ParserOverrides(Character delimiter, Charset encoding, boolean hasHeader,
                    boolean bomStrip, List<String> nullValues, List<String> columns) {
      this(delimiter, encoding, hasHeader, bomStrip, nullValues, columns, false, null);
    }
  }

  /** The {@code parser} key naming the columns a file may come without (#2721). */
  public static final String OPTIONAL_COLUMNS = "optional_columns";

  /** The {@code parser.short_rows} value that skips the too-short lines before the table (#1863). */
  public static final String SKIP_LEADING = "skip-leading";

  /**
   * Reads the {@code parser} sub-map into {@link ParserOverrides}. Never returns null: an unset
   * delimiter/encoding stays {@code null} (→ auto-detected per file by {@link #effectiveConfig}),
   * while the remaining parser fields always carry their configured value — so options like
   * {@code bom_strip}/{@code null_values}/{@code columns} are honored even when delimiter+encoding
   * are left to auto-detection.
   */
  static ParserOverrides buildParserOverrides(Map<String, Object> parser) {
    Object delim = parser.get("delimiter");
    Object enc = parser.get("encoding");
    boolean hasHeader = !Boolean.FALSE.equals(parser.get("has_header"));   // default true
    boolean bomStrip = !Boolean.FALSE.equals(parser.get("bom_strip"));     // default true
    @SuppressWarnings("unchecked")
    List<String> columns = parser.get("columns") instanceof List<?> l ? (List<String>) l : null;
    @SuppressWarnings("unchecked")
    List<String> nullValues = parser.get("null_values") instanceof List<?> n
        ? (List<String>) n : List.of("", "NULL", "null", "#N/A");
    Charset charset = enc != null ? Charset.forName(enc.toString()) : null;
    // #1415: one line = one row, one column (`line` unless renamed); the validator refuses the keys this replaces.
    if (Boolean.TRUE.equals(parser.get("lines"))) {
      return new ParserOverrides(CsvFileReader.Config.LINES, charset, false, bomStrip, nullValues,
          columns != null && !columns.isEmpty() ? columns : List.of("line"));
    }
    Character delimiter = (delim != null && !delim.toString().isEmpty()) ? delim.toString().charAt(0) : null;
    Object esc = parser.get("escape");   // #1877: validated to one character; blank is none
    Character escape = (esc != null && !esc.toString().isEmpty()) ? esc.toString().charAt(0) : null;
    return new ParserOverrides(delimiter, charset, hasHeader, bomStrip, nullValues, columns,
        SKIP_LEADING.equals(parser.get("short_rows")), escape, parser.get(OPTIONAL_COLUMNS) instanceof List<?> names
            ? names.stream().map(String::valueOf).collect(Collectors.toSet()) : Set.of());
  }

  /**
   * Per-file effective {@link CsvFileReader.Config}: auto-detect encoding + delimiter for the file,
   * then apply the explicit overrides on top. This preserves auto-detection for the aspects the user
   * left unset while still honoring every configured parser field.
   */
  static CsvFileReader.Config effectiveConfig(Path file, ParserOverrides o) {
    return merge(file, o, o.encoding() != null ? o.encoding() : EncodingDetector.detect(file));
  }

  /**
   * The same, inside a run: a weak guess is said to the run's notes (#1885). {@code label} names the source file in what
   * the run says: a remote file is read from a temporary copy.
   */
  static CsvFileReader.Config effectiveConfig(Path file, ParserOverrides o, RunScope scope, String label) {
    if (o.encoding() != null) return merge(file, o, o.encoding());   // a declared encoding guesses nothing
    EncodingDetector.Guess guess = guessOnce(file, scope);
    if (guess.weak()) RunNotes.of(scope).note(new GuessedEncodingsKey(), GuessedEncodings::new).add(label, guess);
    return merge(file, o, guess.charset());
  }

  /**
   * The guess of {@code file}, kept for the run under the file's identity: a guess reads the whole file (#2712), and a
   * run asks for it at every chunk. A file whose identity the system does not give is guessed each time.
   */
  static EncodingDetector.Guess guessOnce(Path file, RunScope scope) {
    ContentKey identity = ContentKey.of(file);
    if (identity == null) return EncodingDetector.guess(file);
    return scope.resource(new GuessKey(identity), () -> new Kept<>(EncodingDetector.guess(file))).value();
  }

  /** The run-scope key of a file's guess, beside its fingerprint under {@link ContentKey}. */
  private record GuessKey(ContentKey file) {}

  private static CsvFileReader.Config merge(Path file, ParserOverrides o, Charset encoding) {
    return new CsvFileReader.Config(
        encoding,
        o.delimiter() != null ? o.delimiter()
            : DelimiterDetector.detect(file, encoding, o.hasHeader() ? null : o.columns(), o.escape()),
        o.hasHeader(), o.bomStrip(), o.nullValues(), o.columns(), o.skipLeadingShortRows(), o.escape());
  }

  /** The run-scope key of {@link GuessedEncodings}: one per run. */
  record GuessedEncodingsKey() {}

  /** A file the hub could not read or copy, in its own words (#2656): its cause's message is a path on the server. */
  static final class LocalFileFailure extends RuntimeException implements AuthoredRunFailure {
    LocalFileFailure(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * The files of a run whose encoding was only guessed (#1885), said as ONE sentence: the first file, what was chosen for
   * it, and how many others were guessed too. A folder of a thousand files is one sentence on the run row, not a thousand.
   * A file is counted once, however many windows read it.
   */
  static final class GuessedEncodings implements RunNotes.Note {
    private final Set<String> files = new LinkedHashSet<>();
    private String firstFile;
    private EncodingDetector.Guess first;

    void add(String file, EncodingDetector.Guess guess) {
      if (files.add(file) && first == null) {
        firstFile = file;
        first = guess;
      }
    }

    /** #2442: rows read under a guess may hold wrong letters until the file is read again under a declared one. */
    @Override
    public boolean doubtsContent() {
      return true;
    }

    /** Worded for the integrator who can declare {@code parser.encoding}. */
    @Override
    public String sentence() {
      String charset = first.charset().name();
      String more = files.size() > 1 ? "; " + (files.size() - 1) + " more file(s) were guessed too" : "";
      return firstFile + ": the encoding was guessed as " + charset + " (confidence " + first.confidence() + "%), not declared — "
          + "a guess can read a DOS code page (CP850, CP437) as another page, and the accents come out wrong; "
          + "declare parser.encoding: " + charset + " if it is right, the file's real encoding if not — "
          + "a declared encoding is not a guess, and the next runs stop being Partial" + more;
    }
  }

  @Override
  public ItemReader<Map<String, Object>> reader(ConnectorContext ctx) {
    Map<String, Object> transport = resolveTransport(ctx.config());
    String kind = String.valueOf(transport.getOrDefault("kind", LOCAL));
    ParserOverrides overrides = parserOverrides(ctx);

    if (LOCAL.equals(kind)) {
      Object pathObj = transport.get("path");
      if (pathObj == null || pathObj.toString().isBlank()) {
        throw new ConfigValidationException("csv-file connector: missing transport.path");
      }
      // #1452: a mapping whose cell hooks carry values row to row is reset at each file, so it reads one per chunk.
      JsonNode mapping = mappingOf(ctx.config());
      boolean oneFilePerChunk = mapping != null && mappingEngine.carriesState(HookInvocation.parseList(mapping, "cell"));
      // relative to the tenant's folder of the root (#2001): the reader gets the absolute path it names
      return new CsvGlobCursorReader(localRoots.forTenant(ctx.tenantId()),
          localRoots.resolve(ctx.tenantId(), pathObj.toString()), overrides,
          CsvFullRefresh.stateFile(ctx.config()).isPresent(),
          oneFilePerChunk, () -> requiredColumns(ctx, overrides));
    }
    // Pass the FULL config — the remote reader needs top-level after_process / archive_path
    // (the apply handler stores them as siblings of transport, not inside it).
    return new FileSourceCursorReader(ctx.config(), overrides, fileSourceRegistry,
        FolderFiles.of(adminDs, ctx.tenantId(), ctx.endpointId(), () -> CursorPlace.ofRun(ctx.scope())), () -> requiredColumns(ctx, overrides));
  }

  /** The columns each file's header must hold (#2721), asked as a header is read: an Entity may come at any time. */
  private RequiredColumns requiredColumns(ConnectorContext ctx, ParserOverrides overrides) {
    if (mappingEngine == null) return RequiredColumns.NONE;   // a type built by hand, which knows no hook
    MappingTarget.Table target = tableOf(ctx.configValue("name", String.class), ctx.config(),
        CsvFullRefresh.stateFile(ctx.config()).isPresent());
    Set<String> read = entities.columnsReadFrom(ctx.tenantId(), target.name());
    read.removeAll(DynamicTableWriter.SYSTEM_COLUMNS);   // the hub writes those itself
    if (target.marksSeen()) read.remove(DynamicTableWriter.SEEN_RUN);
    else read.removeAll(FileOrder.COLUMNS);
    return new RequiredColumns(mappingEngine.sourceColumns(mappingOf(ctx.config())), read, overrides.optionalColumns());
  }

  /**
   * Persists the read rows into the hub table {@code connector.t_<name>} (auto-schema:
   * columns inferred from the source rows). Without this the engine would only count reads.
   * Writes go through {@link MappingEngine} → {@code MultiTargetWriter} → {@code DynamicTableWriter}
   * (RLS + tenant_id + lineage columns), the same machinery jdbc uses.
   *
   * <p>If the connector config carries a {@code mapping} block, its {@code dataset}, {@code row}
   * and {@code cell} hooks are applied before writing — enabling declarative transformations
   * (e.g. Kotlin scripts). Dataset hooks are chunk-scoped by contract (they may rewrite the
   * whole chunk, never more).
   */
  @Override
  public ItemWriter<?> writer(ConnectorContext ctx) {
    String table = ctx.configValue("name", String.class);
    // one file is its table's whole state; of a folder, each row says which file it comes from (#2856)
    MappingSpec spec = buildSpec(table, ctx.config(),
        CsvFullRefresh.isFullRefresh(ctx.config()) ? null : folderFile(ctx));
    // Built through MappingEngine.itemWriter — the seam that reaches the ItemWriter.prepare hook
    // (a bare write-only lambda cannot override it). buildSpec carries no rag target today, but a
    // mapping block that declares one hoists its embedding out of the write transaction for free
    // through this same seam, exactly like jdbc-generic.
    return mappingEngine.itemWriter(spec);
  }

  /**
   * A full refresh starts on an empty stage: the rows a stopped run left there are never published (#2716), and runs
   * that stop one after the other would pile theirs up.
   */
  @Override
  public RunStart runStart(ConnectorContext ctx, ConnectorCursor cursor) {
    if (CsvFullRefresh.isFullRefresh(ctx.config())) {
      String table = ctx.configValue("name", String.class);
      stage.discard(tableOf(table, ctx.config(), true), ctx.tenantId(), sourceOf(table));
    }
    return RunStart.none();
  }

  /** The file a refused full refresh read waits to be read whole (#2892): gone before then, the next run says so. */
  @Override
  public ConnectorCursor afterUnfinishedStream(ConnectorContext ctx) {
    return CsvFullRefresh.isFullRefresh(ctx.config()) ? CsvFullRefresh.REFUSED : ConnectorCursor.empty();
  }

  /**
   * The full refresh (#1195, #2270): a run that read the whole of one file (local, or an sftp file declared a
   * snapshot) removes the rows the file no longer holds — see {@link CsvFullRefresh} for when, and for the two guards.
   */
  @Override
  public StreamEnd endOfStream(ConnectorContext ctx) {
    if (!CsvFullRefresh.isFullRefresh(ctx.config())) judgeFolder(ctx);
    // A file skipped as unchanged was not read: nothing to sweep, only something to say (#1371).
    long unchanged = Unchanged.of(ctx.scope()).files;
    if (unchanged > 0) return new StreamEnd.Unchanged(unchanged);
    // A remote file read and left where it was (#1382): a drop folder removes no rows, nothing else to say. A
    // declared snapshot is never archived (#2270): it never lands here.
    // Exclusive with Unchanged: only the local reader and a remote snapshot count unchanged files (#2360), only a
    // remote drop folder archives (a local connector's after_process is refused, a snapshot is left in place).
    long notArchived = ctx.scope().resource(new FileSourceCursorReader.NotArchivedKey(),
        FileSourceCursorReader.NotArchived::new).paths.size();
    if (notArchived > 0) return new StreamEnd.NotArchived(notArchived);
    if (CsvFullRefresh.stateFile(ctx.config()).isEmpty()) return new StreamEnd.Removed(0);
    // Built here when no read of this run started the file (an unchanged file is not read): no sweep.
    CsvFullRefresh.Pass pass = ctx.scope().resource(new CsvFullRefresh.PassKey(),
        () -> new CsvFullRefresh.Pass(null));
    String table = ctx.configValue("name", String.class);
    MappingTarget.Table spec = tableOf(table, ctx.config(), true);
    String source = sourceOf(table);
    // A run that found no file (gone, renamed) has nothing to publish.
    if (!pass.read()) return new StreamEnd.Removed(0);
    // The run's rows wait in the stage (#2268): published whole below, or discarded with the refusal.
    // Before any count: rows of two versions are published by no run, whether or not one would go.
    if (pass.changed) {
      stage.discard(spec, ctx.tenantId(), source);
      return new StreamEnd.Refused(CsvFullRefresh.CHANGED_WHILE_READ);
    }
    RefreshStage.Count n = stage.count(spec, ctx.tenantId(), source, ctx.runId(), ctx.scope());
    // read whole from its first row and published, it replaced what an earlier run emptied (#2470) and, under a
    // declared encoding, what a guess read (#2442)
    boolean declared = parserOverrides(ctx).encoding() != null;
    // The guards speak only when rows would go: a first run, or one that met every row, has
    // nothing to remove and nothing to refuse.
    if (n.unseen() == 0) {
      stage.publish(spec, ctx.tenantId(), source, ctx.runId(), ctx.connectorId(), false, ctx.scope());
      return new StreamEnd.Removed(0, true, declared);
    }
    StreamEnd refusal = refusal(ctx, pass, n);
    if (refusal != null) {
      stage.discard(spec, ctx.tenantId(), source);
      return refusal;
    }
    // Every unseen version goes; the run reports the rows the source lost, not the versions replaced (#1544).
    long deleted = stage.publish(spec, ctx.tenantId(), source, ctx.runId(), ctx.connectorId(), true, ctx.scope()).removed();
    return new StreamEnd.Removed(Math.min(deleted, n.lost()), true, declared);
  }

  /** The connector's {@code parser:} block as the reader reads it — the encoding #2442 asks included. */
  private static ParserOverrides parserOverrides(ConnectorContext ctx) {
    @SuppressWarnings("unchecked")
    Map<String, Object> parser = ctx.config().get("parser") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    return buildParserOverrides(parser);
  }

  /** The guard that refuses this full refresh, or null when none does (#1195). */
  private StreamEnd refusal(ConnectorContext ctx, CsvFullRefresh.Pass pass, RefreshStage.Count n) {
    if (pass.events == 0) return new StreamEnd.Refused(CsvFullRefresh.EMPTY_FILE);
    // in a transaction of its own: the stream is ended outside the chunk's (#2830), and RLS answers inside one only
    long unread = QuarkusTransaction.joiningExisting().call(() -> deadLetters.countByRun(ctx.runId()));
    if (unread > 0) return CsvFullRefresh.deadLettered(unread, ctx.runId());
    double max = CsvFullRefresh.maxRemoved(ctx.config());
    return n.shrinksBeyond(max) ? CsvFullRefresh.refused(n, max) : null;
  }

  /**
   * A file run attests when the newest version it read to its end was written (#2248), never the run's start: the
   * file says when its producer cut it. A file found as last read, or no file, attests nothing.
   */
  @Override
  public Optional<Instant> sourceCoverage(RunScope scope, Instant runStart) {
    return FilesRead.newest(scope);
  }

  /** The {@code _source} a csv run stamps: its mapping id, which {@link #buildSpec} names. */
  static String sourceOf(String table) {
    return "csv:" + table;
  }

  /** The hub table a csv connector writes; {@code marksSeen} when its source is one file (#1195). */
  static MappingTarget.Table tableOf(String table, Map<String, Object> config, boolean marksSeen) {
    return tableOf(table, config, marksSeen, null);
  }

  private static MappingTarget.Table tableOf(String table, Map<String, Object> config, boolean marksSeen,
                                             Supplier<SourceFile> file) {
    return new MappingTarget.Table("connector", "t_" + table, /* autoSchema */ true,
        MappingTarget.OnConflict.SKIP, parseIndexes(config), marksSeen, null, file);
  }

  /**
   * Builds a {@link MappingSpec} for writing to {@code connector.t_<table>}.
   * When the connector config contains a {@code mapping} block, its {@code dataset}, {@code row}
   * and {@code cell} hook lists are parsed and included; otherwise the spec has no hooks (1:1 dump).
   */
  @SuppressWarnings("unchecked")
  private static List<MappingTarget.Index> parseIndexes(Map<String, Object> config) {
    Object raw = config.get("indexes");
    if (!(raw instanceof List<?> list)) return List.of();
    var out = new ArrayList<MappingTarget.Index>(list.size());
    for (Object o : list) {
      if (o instanceof Map<?, ?> m && m.get("columns") instanceof List<?> cols && !cols.isEmpty()) {
        out.add(new MappingTarget.Index(
            cols.stream().map(String::valueOf).toList(), Boolean.TRUE.equals(m.get("unique"))));
      }
    }
    return out;
  }

  /** The connector's {@code mapping} block, or null without one — read the same way by the writer's spec and the reader. */
  private static JsonNode mappingOf(Map<String, Object> config) {
    return config.get("mapping") instanceof Map<?, ?> mapping ? M.valueToTree(mapping) : null;
  }

  /** #2856: the folder read to its end, what its files changed is known; nothing when none was read since the last time. */
  private void judgeFolder(ConnectorContext ctx) {
    ReadingFile reading = ReadingFile.of(ctx.scope());
    UUID lot = lot(ctx);
    if (!reading.read() && lot.equals(ctx.runId())) return;
    try {
      folders.end(tableOf(ctx.configValue("name", String.class), ctx.config(), false), ctx.tenantId(), ctx.connectorId(), ctx.runId(), lot,
          reading.redated());
    } catch (RuntimeException e) {
      throw new FolderNotJudgedException(e);
    }
  }

  /** The file of each chunk, with the lot of runs it is judged in, asked before the first one is written. */
  private Supplier<SourceFile> folderFile(ConnectorContext ctx) {
    lot(ctx);
    return ReadingFile.of(ctx.scope())::file;
  }

  private UUID lot(ConnectorContext ctx) {
    return ReadingFile.of(ctx.scope()).lot(() -> folders.lot(ctx.endpointId(), ctx.runId()));
  }

  static MappingSpec buildSpec(String table, Map<String, Object> config) {
    return buildSpec(table, config, null);
  }

  @SuppressWarnings("unchecked")
  private static MappingSpec buildSpec(String table, Map<String, Object> config, Supplier<SourceFile> file) {
    // DDL-injection boundary (layer 2, alongside the escaping fix in RlsDdl): `table` is prefixed
    // with `t_` and handed straight to DDL that DynamicTableWriter executes on the BYPASSRLS admin
    // datasource, so refuse anything that is not a plain identifier before that happens.
    // CsvFileConnectorApplyHandler already slugs the manifest name before it reaches this method,
    // but buildSpec is also directly callable, so it must not rely on that upstream sanitization.
    if (!SqlIdentifiers.isPlainIdentifier(table)) {
      throw new ConfigValidationException(
          "config key 'name' must be a plain identifier (letters, digits, underscore; not starting with a digit): " + table);
    }
    MappingTarget target = new MappingTarget(null,
        tableOf(table, config, CsvFullRefresh.stateFile(config).isPresent(), file), null, null);
    return MappingSpec.fromBlock(sourceOf(table), target, "dump of " + table, mappingOf(config));
  }

  // -----------------------------------------------------------------------

  /** What the run's scope keys the folder listing by: one pattern, one listing. */
  record LocalListingKey(String pathPattern) {}

  /** The run-scope key of {@link Unchanged}: one per run, the read counts and endOfStream reports. */
  private record UnchangedKey() {}

  /**
   * One file's bytes, as its identity names them (#1452): a copy can restore a size and an mtime ({@code cp -p}), never a
   * ctime, which every write moves.
   */
  record ContentKey(String path, long size, String lastModified, String changed) {

    /** {@code file}'s, or null where the system names no ctime: nothing then proves its bytes were kept. */
    static ContentKey of(Path file) {
      try {
        return new ContentKey(file.toString(), Files.size(file), Files.getLastModifiedTime(file).toInstant().toString(),
            String.valueOf(Files.getAttribute(file, "unix:ctime")));
      } catch (UnsupportedOperationException | IllegalArgumentException | IOException unknown) {
        return null;
      }
    }
  }

  /** A value the run keeps about one file's bytes: its SHA-256, its guessed encoding. */
  private record Kept<T>(T value) implements AutoCloseable {
    @Override
    public void close() {
      // holds no resource
    }
  }

  /** Files the run did not read because they had not changed since they were read to the end (#1371). */
  static final class Unchanged implements AutoCloseable {
    long files;

    /** The run's count, which the local reader and a remote snapshot fill (#2360). */
    static Unchanged of(RunScope scope) {
      return scope.resource(new UnchangedKey(), Unchanged::new);
    }

    @Override
    public void close() {
      // holds no resource; the run scope only keeps AutoCloseables
    }
  }

  /** How many times the run met the end of a file that then grew. Holds no resource; the scope only keeps {@code AutoCloseable}s. */
  private static final class Growing implements AutoCloseable {
    private record Key(String file) {}

    int looks;

    static Growing of(RunScope scope, Path file) {
      return scope.resource(new Key(file.toString()), Growing::new);
    }

    @Override
    public void close() {
      // nothing to release
    }
  }

  /** The folder as the run's first chunk found it. Holds no resource; the scope only keeps {@code AutoCloseable}s. */
  record LocalListing(List<Path> files) implements AutoCloseable {
    @Override
    public void close() {
      // nothing to release
    }
  }

  /**
   * Glob + row-based cursor reader.
   *
   * <p>Cursor JSON: {@code {"type":"CsvFile","file":"<path>","rowsProcessed":<N>}} where {@code N}
   * counts <em>events consumed</em> — good rows plus isolated malformed rows — so resume never
   * re-reads or re-dead-letters an event already processed.
   *
   * <p><b>Contract (A9, stated 2026-07-25):</b> resume positions by the cursor file's index in
   * the LEXICALLY sorted glob result — the drop directory must grow with monotonically
   * increasing names (date-prefixed files). A file arriving later with a lexically earlier
   * name sorts before the cursor and is treated as already ingested, silently. Lifting this
   * means per-file completion tracking (the FileSource cursor model) — a redesign, deliberate
   * and demand-triggered, same posture as local after_process (refused at validate).
   *
   * <p>Algorithm per {@code read()} call:
   * <ol>
   *   <li>Take the sorted file list from the run's scope: the glob is listed once, at the first chunk
   *       of the run, and every later chunk reads that same list.</li>
   *   <li>Decode cursor → current file path + events already consumed.</li>
   *   <li>Locate current file index in the list (start at 0 if cursor empty).</li>
   *   <li>Stream the file from the already-consumed position, filling the chunk with good rows and
   *       buffering malformed rows for the DLQ, stopping once the chunk is full.</li>
   *   <li>If the file is exhausted before {@code chunkSize}, advance to next file (events=0).</li>
   *   <li>Return HasMore with updated cursor, or EndOfStream when all files consumed.</li>
   * </ol>
   */
  static class CsvGlobCursorReader implements ItemReader<Map<String, Object>> {

    private static final Logger LOG = Logger.getLogger(CsvGlobCursorReader.class);

    private final LocalRoot root;
    private final String pathPattern;
    private final ParserOverrides overrides;
    /** One reader per CsvGlobCursorReader lifetime, so its parse-work counter spans the run. */
    private final CsvFileReader reader;
    /**
     * The transport behind this reader's files. Local is always seekable, but the fast-path
     * guard still checks the {@link SeekableSource} capability structurally — absence of the
     * interface IS the fallback configuration, and the remote wiring reuses the same fork.
     */
    private final FileSource source;
    /** One plain local file: the run records whether it started that file at its first row (#1195). */
    private final boolean holdsTheSourceState;
    /** #1452: a mapping that carries values row to row gets one file per chunk — it cannot see a file end inside one. */
    private final boolean oneFilePerChunk;
    /** Whether the last {@link #read} began at a file's first record. */
    private boolean startsAFile;
    /** The run's scope, where the files' content fingerprints are kept. */
    private RunScope scope;
    /** The run, as the positions it stores name it (#2716). */
    private String run;
    private List<Path> resolvedFiles;
    private final List<MalformedRecord> malformedBuffer = new ArrayList<>();

    /** @throws ConfigValidationException when the path lies outside {@code root} (#2001) */
    CsvGlobCursorReader(LocalRoot root, String pathPattern, ParserOverrides overrides, boolean holdsTheSourceState,
                        boolean oneFilePerChunk) {
      this(root, pathPattern, overrides, holdsTheSourceState, oneFilePerChunk, () -> RequiredColumns.NONE);
    }

    CsvGlobCursorReader(LocalRoot root, String pathPattern, ParserOverrides overrides, boolean holdsTheSourceState,
                        boolean oneFilePerChunk, Supplier<RequiredColumns> required) {
      this.reader = new CsvFileReader(required);
      this.root = root;
      this.pathPattern = pathPattern;
      this.overrides = overrides;
      this.source = new LocalFileSource(root, pathPattern);
      this.holdsTheSourceState = holdsTheSourceState;
      this.oneFilePerChunk = oneFilePerChunk;
    }

    @Override
    public boolean startsAFile() {
      return startsAFile;
    }

    /** Test-visible: records tokenized across every window this reader has run (O(R) proof). */
    long rowsTokenized() {
      return reader.rowsTokenized();
    }

    @Override
    public List<MalformedRecord> drainMalformed() {
      var out = List.copyOf(malformedBuffer);
      malformedBuffer.clear();
      return out;
    }

    /**
     * Three movements: resolve where the cursor left off, walk the files filling one chunk, encode
     * what remains. The loop is the only part that carries state, so it is the only part extracted.
     */
    @Override
    public ReadResult<Map<String, Object>> read(int chunkSize, ConnectorCursor cursor, ConnectorContext ctx) {
      startsAFile = false;
      scope = ctx.scope();
      run = String.valueOf(ctx.runId());
      resolveFiles(ctx);
      boolean refused = CsvFullRefresh.refused(cursor);
      CsvCursor stored = cursor.isEmpty() || refused ? null : decodeCursor(cursor);
      if (resolvedFiles.isEmpty()) {
        if (holdsTheSourceState && (refused || stored != null && stored.rowsProcessed() > 0 && !stored.fullyRead())) {
          throw CsvFullRefresh.goneUnpublished(root.named(Path.of(pathPattern)));
        }
        return new ReadResult.EndOfStream<>(List.of());
      }

      CsvCursor start = stored == null ? new CsvCursor(resolvedFiles.get(0).toString(), 0L) : stored;

      int fileIndex = indexOfFile(start.file());
      if (fileIndex < 0) {
        fileIndex = firstFileAfterGone(start);
        if (fileIndex < 0) return new ReadResult.EndOfStream<>(List.of());
        start = new CsvCursor(resolvedFiles.get(fileIndex).toString(), 0L);
      } else if (start.fullyRead()) {
        // The run that wrote this cursor read the file to its end. Unchanged bytes: nothing to
        // read, go on with the next file. Anything else (replaced in place, grown, unreadable):
        // read it again in full — the table deduplicates, and a replaced file must not be
        // resumed at a row count that belonged to its previous content.
        // Size and mtime survive a copy that keeps them (docker cp, cp -p, rsync -t): with no etag,
        // the content's fingerprint decides (#1371). A token from before it carries none.
        Path file = listed(fileIndex);
        FileDescriptor now = describe(file);
        if (start.version() != null && start.version().matches(now, () -> contentHash(file))) {
          Unchanged.of(ctx.scope()).files++;
          if (++fileIndex >= resolvedFiles.size()) return new ReadResult.EndOfStream<>(List.of());
          start = new CsvCursor(resolvedFiles.get(fileIndex).toString(), 0L);
        } else {
          start = new CsvCursor(start.file(), 0L);
        }
      } else if (startsOver(start, fileIndex)) {
        start = new CsvCursor(start.file(), 0L);
      }

      // #1452: a chunk that begins at a file's first record starts a carrying mapping empty; one that resumes mid-way
      // does so on the same bytes only.
      startsAFile = start.rowsProcessed() == 0;
      if (oneFilePerChunk && !startsAFile) refuseChangedBytes(start, listed(fileIndex));

      CsvFullRefresh.Pass pass = null;
      FileDescriptor version = null;
      if (holdsTheSourceState) {
        FileDescriptor first = version = describe(listed(fileIndex));
        pass = ctx.scope().resource(new CsvFullRefresh.PassKey(), () -> new CsvFullRefresh.Pass(first));
      }

      List<Map<String, Object>> chunk = new ArrayList<>(chunkSize);
      Walk walk = fillChunk(chunk, chunkSize, fileIndex, start);
      if (pass != null) pass.observe(version, describe(listed(fileIndex)), chunk.size() + malformedBuffer.size());

      if (walk.fileIndex() >= resolvedFiles.size()) {
        // The list is read to its end. The run ends here, so it hands over the finished position
        // itself: without it the stored cursor stays on the last file mid-way, and archiving that
        // file would lose its place. A read that found nothing new leaves the stored one alone.
        if (chunk.isEmpty() && malformedBuffer.isEmpty()) return new ReadResult.EndOfStream<>(chunk);
        return new ReadResult.EndOfStream<>(chunk,
            wrap(CsvCursor.finished(walk.file(), walk.consumed(), walk.read())));
      }
      return new ReadResult.HasMore<>(chunk, encodeCursor(walk));
    }

    /**
     * Whether a file another run left half-read is read again from its first row (#2716): always when the file is the
     * table; in a drop folder, when it is no longer the file that run read, whose row count says nothing of this one, or when
     * that run split it on another delimiter, whose records are not cut at the same lines (#2699). A
     * position stored before positions named a version cannot tell, and resumes. A carrying mapping refuses changed
     * bytes itself (#1452). A run goes on from its own positions, or fails on a file replaced since
     * ({@link #stillTheFile}).
     */
    private boolean startsOver(CsvCursor start, int fileIndex) {
      if (start.rowsProcessed() == 0 || run.equals(start.run())) return false;
      if (holdsTheSourceState) return true;
      if (oneFilePerChunk) return false;
      Path file = listed(fileIndex);
      return start.version() != null && !start.version().matches(describe(file), () -> contentHash(file))
          || !start.splitOn(effectiveConfig(file, overrides, scope, root.named(file)).delimiter());
    }

    /**
     * Where the walk stopped: the file it is on, how much of it is consumed, its last window, and the version of that file
     * its rows came from (#2829).
     */
    record Walk(int fileIndex, String file, long consumed, WindowOutcome last, CsvCursor.Version read) {}

    /**
     * Walks files from {@code fileIndex}, one window at a time, until the chunk is full or the files
     * run out. Good rows stream straight into {@code chunk} and malformed ones into the buffer, so
     * the unread tail of a large file is never parsed or materialized.
     */
    Walk fillChunk(List<Map<String, Object>> chunk, int chunkSize, int fileIndex, CsvCursor start) {
      String currentFile = start.file();
      long recordsConsumed = start.rowsProcessed();   // events consumed (good + malformed)
      WindowOutcome last = null;
      CsvCursor.Version read = null;   // taken BEFORE the file is read: a change during the read shows at the next look

      while (fileIndex < resolvedFiles.size()) {   // the chunk is empty here: it stops at the first file that gave a row
        // listed inside the root, judged again now: a swap for a link since the listing is caught here (#2001)
        Path file = listed(fileIndex);
        FileDescriptor stat = describe(file);
        boolean isCursorFile = file.toString().equals(currentFile);
        long skip = isCursorFile ? recordsConsumed : 0L;
        // elsewhere the changed file was refused above (a carrying mapping), or refuses the run at its end (a full refresh)
        read = skip == 0 ? fingerprinted(file) : plainDropFolder() ? stillTheFile(file, start.version(), skip) : start.version();

        ReadingFile reading = ReadingFile.of(scope);
        if (read != null) reading.at(root.named(file), Instant.parse(read.lastModified()), skip == 0);
        else if (stat != null) reading.at(root.named(file), stat.lastModified(), skip == 0);

        // The cursor's checkpoint belongs to the cursor's own file: a later file of the walk starts
        // from byte 0 even when its size and modification time happen to equal the cursor file's.
        boolean startsFromCursor = file.toString().equals(start.file());
        int malformed = malformedBuffer.size();
        last = readOneWindow(file, skip, chunkSize, chunk, startsFromCursor ? start : null);

        if (last.exhausted()) {
          // replaced during this window, its first one or not, it is met by no later one: the next file takes the position on
          if (plainDropFolder()) {
            CsvCursor.Version now = stillTheFile(file, read, skip + last.consumed());
            // Lines added once the end was met: no later run comes back for them when another file follows. This window is
            // read again, and what it read thrown away: the last line it met may have been cut in its middle.
            if (read != null && now.size() > read.size()) {
              boolean another = fileIndex + 1 < resolvedFiles.size();
              boolean again = Growing.of(scope, file).looks++ < LOOKS;
              if (!again && another) throw stillWritten(file);
              // the last file, a log that grows for ever, is left: the next run sees that it changed
              if (again) {
                chunk.clear();
                malformedBuffer.subList(malformed, malformedBuffer.size()).clear();
                currentFile = file.toString();
                recordsConsumed = skip;
                last = new WindowOutcome(0, false);
                continue;
              }
            }
            if (now != null) reading.ended(Instant.parse(now.lastModified()));
          }
          FilesRead.of(scope).readToItsEnd(stat);
          fileIndex++;
          if (fileIndex < resolvedFiles.size()) {
            currentFile = resolvedFiles.get(fileIndex).toString();
            recordsConsumed = 0;
            // A chunk holds the rows of one file: its writer says which (#2856), and a carrying mapping starts the next one
            // empty (#1452). Unless this file gave no row: an empty chunk reads as the end of the run, so the chunk goes on
            // into the next file, whose first row is then its first.
            if (!chunk.isEmpty()) break;
            startsAFile = true;
          } else {
            // the list is done: the walk reports the last file and its row count
            currentFile = file.toString();
            recordsConsumed = skip + last.consumed();
          }
        } else {
          currentFile = file.toString();
          recordsConsumed = skip + last.consumed();
          break;
        }
      }
      return new Walk(fileIndex, currentFile, recordsConsumed, last, read);
    }

    /** Neither the table's one file nor a mapping that carries values: a file is resumed mid-way, grown or not. */
    private boolean plainDropFolder() {
      return !holdsTheSourceState && !oneFilePerChunk;
    }

    /**
     * One window's outcome: the plain consumed/exhausted pair plus, when the window ran on the
     * checkpoint path, the cursor payload — ABSOLUTE anchor, headers. All-null
     * checkpoint fields → the cursor stays legacy-shaped.
     */
    record WindowOutcome(long consumed, boolean exhausted,
                                 Long anchorByte, Long charDelta, Long lineBase,
                                 List<String> headers, String encoding, String delimiter) {
      /** No checkpoint. */
      WindowOutcome(long consumed, boolean exhausted) {
        this(consumed, exhausted, null, null, null, null, null, null);
      }
    }

    /**
     * THE FORK — guarded fast path vs. the present (lot-5b design (A), ratified doctrine):
     * the fast path is opt-in behind verified preconditions — seekable transport AND
     * checkpoint-allowlisted charset AND (for a resume) a complete checkpoint whose version
     * token still matches the file's bytes. ANY precondition false, or ANY failure while
     * seeking/resuming, drops to today's skip-parse path, untouched — the worst case is the
     * present, never worse. Correctness lives in the fallback; the fast path only ever buys
     * speed.
     */
    WindowOutcome readOneWindow(Path file, long skip, int limit,
                                List<Map<String, Object>> chunk, CsvCursor incoming) {
      CsvFileReader.Config cfg = effectiveConfig(file, overrides, scope, root.named(file));
      if (source instanceof SeekableSource seekable && CheckpointingReader.canCheckpoint(cfg.encoding())) {
        FileDescriptor now = describe(file);
        if (now != null) {
          WindowOutcome fast = null;
          if (incoming != null && incoming.hasCheckpoint() && incoming.countedIn(cfg.encoding())
              && incoming.splitOn(cfg.delimiter())
              && incoming.version().matches(now)) {
            fast = tryResumedWindow(seekable, now, incoming, cfg, limit, chunk);
          } else if (skip == 0) {
            // Start of a file (fresh run, or the next file of the glob): read it through the
            // checkpointing reader from byte 0 — same parse, same order — so the cursor can
            // carry a checkpoint for the NEXT window. A mid-file legacy cursor (skip > 0)
            // deliberately does NOT take this route: old cursors ride the fallback, per design.
            fast = tryFirstWindow(seekable, now, cfg, limit, chunk);
          }
          if (fast != null) return fast;
        }
      }
      // FALLBACK — today's skip-parse path, byte for byte.
      CsvFileReader.Window w = readWindowPlain(file, cfg, skip, limit, chunk);
      return new WindowOutcome(w.consumed(), w.fileExhausted());
    }

    /** Resume at the cursor's checkpoint. Returns null (→ fallback) if seek/resume fails. */
    private WindowOutcome tryResumedWindow(SeekableSource seekable, FileDescriptor now,
                                           CsvCursor incoming, CsvFileReader.Config cfg,
                                           int limit, List<Map<String, Object>> chunk) {
      CheckpointingReader rdr = openResumed(seekable, now, cfg, incoming);
      if (rdr == null) return null;
      // The header line is behind the anchor: parse with the cursor's captured column names,
      // the same headerless-mode machinery has-header=false files always used.
      CsvFileReader.Config headerless = new CsvFileReader.Config(
          cfg.encoding(), cfg.delimiter(), false, cfg.bomStrip(), cfg.nullValues(), incoming.headers(), false,
          cfg.escape());
      CsvFileReader.CheckpointedWindow w =
          readWindowCheckpointed(rdr, now, headerless, limit, incoming.lineBase(), chunk);
      // Rows are flowing again, so parse failures past this point propagate exactly as on the
      // plain path — falling back NOW would deliver the same rows twice.
      return outcome(w, incoming.anchorByte(), cfg);
    }

    /** First window of a file through the checkpointing reader. Null (→ fallback) if open fails. */
    private WindowOutcome tryFirstWindow(SeekableSource seekable, FileDescriptor now,
                                         CsvFileReader.Config cfg, int limit,
                                         List<Map<String, Object>> chunk) {
      CheckpointingReader rdr;
      InputStream in = null;
      try {
        in = seekable.openAt(now, 0L);
        rdr = new CheckpointingReader(in, cfg.encoding());
      } catch (Exception openFailed) {
        closeQuietly(in);
        LOG.debugf(openFailed, "csv fast path unavailable for %s — using the skip-parse fallback", now.path());
        return null;
      }
      CsvFileReader.CheckpointedWindow w = readWindowCheckpointed(rdr, now, cfg, limit, 0L, chunk);
      return outcome(w, 0L, cfg);
    }

    /** openAt + resume; any failure here is pre-parse (no rows delivered) → safe to fall back. */
    private CheckpointingReader openResumed(SeekableSource seekable, FileDescriptor now,
                                            CsvFileReader.Config cfg, CsvCursor incoming) {
      InputStream in = null;
      try {
        in = seekable.openAt(now, incoming.anchorByte());
        return CheckpointingReader.resume(in, cfg.encoding(), incoming.charDelta());
      } catch (Exception seekOrResumeFailed) {
        closeQuietly(in);
        LOG.warnf(seekOrResumeFailed,
            "csv checkpoint resume failed for %s at byte %d — using the skip-parse fallback",
            now.path(), incoming.anchorByte());
        return null;
      }
    }

    private CsvFileReader.CheckpointedWindow readWindowCheckpointed(
        CheckpointingReader rdr, FileDescriptor now, CsvFileReader.Config cfg,
        int limit, long lineBase, List<Map<String, Object>> chunk) {
      String name = root.named(Path.of(now.path()));
      try {
        return reader.readWindowCheckpointed(rdr, name, cfg,
            0L, limit, lineBase, chunk::add, malformedBuffer::add);
      } catch (Exception e) {
        throw unreadable(name, e);
      }
    }

    private WindowOutcome outcome(CsvFileReader.CheckpointedWindow w, long baseAnchor, CsvFileReader.Config cfg) {
      // The window's checkpoint is relative to the stream it ran on; the cursor stores the
      // absolute byte position, so the next resume seeks the file directly.
      boolean checkpointed = w.nextCheckpoint() != null && !w.headers().isEmpty();
      return new WindowOutcome(w.consumed(), w.fileExhausted(),
          checkpointed ? baseAnchor + w.nextCheckpoint().anchorByte() : null,
          checkpointed ? w.nextCheckpoint().charDelta() : null,
          checkpointed ? w.nextLineBase() : null,
          checkpointed ? w.headers() : null,
          checkpointed ? cfg.encoding().name() : null,
          checkpointed ? String.valueOf(cfg.delimiter()) : null);
    }

    /** Read up to {@code limit} rows from {@code file} starting at {@code skip}, translating the
     *  reader's checked failure into a runtime one. */
    private CsvFileReader.Window readWindowPlain(Path file, CsvFileReader.Config cfg, long skip,
                                                 int limit, List<Map<String, Object>> chunk) {
      String name = root.named(file);
      try {
        return reader.readWindow(CsvFileReader.decoding(file, cfg.encoding()), name, cfg, skip, limit,
            chunk::add, malformedBuffer::add);
      } catch (Exception e) {
        throw unreadable(name, e);
      }
    }

    /**
     * A file this reader could not read, by the name its tenant's manifest gives it. A refusal of the system says why
     * in the hub's words, in place of its own message, which is the absolute path. A header the parser refuses names the
     * file already. Any other failure is said by this sentence, a typed refusal of the hub's (#2683): its cause stays
     * for the log.
     */
    private static RuntimeException unreadable(String name, Exception e) {
      String failed = "csv-file: " + name + " could not be read";
      return switch (e) {
        case ConnectorException refused -> refused;   // the hub's words already: a header refusal names the file, as a remote one says it
        case AccessDeniedException _ -> new LocalFileFailure(failed + ": the hub may not read it", e);
        case NoSuchFileException _ -> new LocalFileFailure(failed + ": it is no longer there", e);
        case FileSystemException _ -> new LocalFileFailure(failed + ": the system refused it", e);
        default -> new ConnectorException(failed, e);
      };
    }


    /**
     * The fingerprint of the file's first {@code size} bytes, hex: a file that grows meanwhile is not hashed further. Null
     * when it cannot be read: a finished token then carries none and is judged on its stat; at a skip check, an
     * unreadable file counts as changed and is read.
     */
    private static String sha256(Path p, long size) {
      try (InputStream in = Files.newInputStream(p)) {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[64 * 1024];
        long left = size;
        for (int n; left > 0 && (n = in.read(buf, 0, (int) Math.min(buf.length, left))) > 0; left -= n) md.update(buf, 0, n);
        return HexFormat.of().formatHex(md.digest());
      } catch (IOException | NoSuchAlgorithmException unreadable) {
        return null;
      }
    }

    /** The version-token source: stat the file. Null (→ fallback) when the stat fails. */
    private static FileDescriptor describe(Path p) {
      try {
        return new FileDescriptor(p.toString(), Files.size(p),
            Files.getLastModifiedTime(p).toInstant(), null);
      } catch (IOException statFailed) {
        return null;
      }
    }

    private static void closeQuietly(InputStream in) {
      if (in != null) {
        try { in.close(); } catch (IOException _) { /* best-effort */ }
      }
    }

    /**
     * The sorted file list of this run: listed on the first ask, then held by the run's scope. A file that
     * appears afterwards waits for the next run; one that disappears fails the read that reaches it.
     */
    private void resolveFiles(ConnectorContext ctx) {
      resolvedFiles = ctx.scope().resource(new LocalListingKey(pathPattern), () -> listing(root, pathPattern)).files();
    }

    /**
     * The listed file at {@code index}, judged against the root again (#2001): listed inside it, it may have been
     * swapped for a link since. Every read of a listed file — its bytes, its fingerprint, its stat — takes its path
     * from here; the helpers that read a path ({@code describe}, {@code sha256}, {@code contentHash},
     * {@code refuseChangedBytes}) are handed a confined one, and the cursor file's fingerprints confine theirs before
     * reading. It narrows the window, it does not close it: a swap between this check and the open is still followed.
     * The drop folder is written by the operator's own transfer, not by a tenant through the hub.
     */
    private Path listed(int index) {
      return root.confine(resolvedFiles.get(index));
    }

    /** A Supplier cannot throw a checked exception: the failure travels as it always has, unchecked. */
    private static LocalListing listing(LocalRoot root, String pathPattern) {
      try {
        return new LocalListing(List.copyOf(CsvGlobResolver.resolve(root, pathPattern)));
      } catch (IOException | DirectoryIteratorException e) {
        Throwable io = e instanceof DirectoryIteratorException d ? d.getCause() : e;
        String why = io instanceof AccessDeniedException ? ": the hub may not read it" : "";
        throw new LocalFileFailure("csv-file: the files of " + root.named(Path.of(pathPattern)) + " could not be listed" + why, e);
      }
    }

    /**
     * The cursor names a file this run no longer resolves: archived, moved or deleted between
     * runs. Returns the index of the first file sorting after it, or -1 when none does (it was the
     * last file, the run is done). A finished cursor knows its file was read in full, so the run
     * goes on there. Any other cursor cannot tell whether the file was fully read, so with files
     * waiting after it the reader refuses rather than guess: ending quietly would leave those
     * files unread for ever, resuming would skip the unread rest of the gone file.
     */
    private int firstFileAfterGone(CsvCursor cursor) {
      Path gone = Path.of(cursor.file());
      int first = -1;
      for (int i = 0; i < resolvedFiles.size() && first < 0; i++) {
        if (resolvedFiles.get(i).compareTo(gone) > 0) first = i;
      }
      if (first < 0 || cursor.fullyRead()) return first;
      throw new ConnectorException("The cursor's file " + root.named(gone) + " is gone, but files sorting after it"
          + " are waiting. Reset the endpoint's cursor to read again from the first file"
          + " (lm endpoint reset-cursor <connector>/<endpoint>).");
    }

    private int indexOfFile(String filePath) {
      for (int i = 0; i < resolvedFiles.size(); i++) {
        if (resolvedFiles.get(i).toString().equals(filePath)) return i;
      }
      return -1;
    }

    private CsvCursor decodeCursor(ConnectorCursor cursor) {
      var node = cursor.value();
      try {
        return CsvCursor.fromJson(node.toString());
      } catch (Exception badCheckpointFields) {
        // Malformed NEW fields must not cost the row position: keep the legacy pair (→ the
        // skip-parse fallback), and only a cursor with neither field restarts from scratch.
        try {
          return new CsvCursor(node.get("file").asText(), node.get("rowsProcessed").asLong());
        } catch (Exception e) {
          return CsvCursor.empty();
        }
      }
    }

    /**
     * The position after a window: the row count, and the checkpoint when the window ran on a seekable, allowlist-charset
     * stream and named a resume point. Mid-file it names the run (#2716) and the version its rows came from, content
     * included (#2829, #1452): a stat survives a same-length copy that keeps the mtime.
     */
    private ConnectorCursor encodeCursor(Walk walk) {
      if (walk.consumed() == 0) return wrap(new CsvCursor(walk.file(), 0L));
      WindowOutcome last = walk.last();
      return wrap(last != null && last.anchorByte() != null
          ? new CsvCursor(walk.file(), walk.consumed(), last.anchorByte(), last.charDelta(), last.lineBase(), last.headers(),
              walk.read(), null, last.encoding(), last.delimiter(), run)
          : new CsvCursor(walk.file(), walk.consumed(), null, null, null, null, walk.read(), null, null, null, run));
    }

    /**
     * #1452: a carrying mapping resumes a file mid-way only on the bytes its stored position and carried values were
     * taken from — a file replaced between two chunks would hand the old file's context to the new file's rows.
     */
    private void refuseChangedBytes(CsvCursor start, Path file) {
      CsvCursor.Version v = start.version();
      if (v == null || v.sha256() == null || !v.matches(describe(file), () -> contentHash(file))) {
        throw new StaleCarryException("csv-file: " + root.named(file) + " is resumed mid-way, but it is no longer the file its "
            + "stored position and carried values were taken from; " + StaleCarryException.RESET);
      }
    }

    /**
     * The version of a drop folder's {@code file} the next rows are read from, when its first {@code consumed} rows came
     * from {@code read} (#2829): the same bytes, or the same with more after them, a file that grew. Any other content is
     * another file, and its first rows would never be read: refused, the next run starting over ({@link #startsOver}).
     * A file that cannot be stated or read keeps {@code read}: the read that follows says why. A position with no
     * fingerprint, stored before #2829, cannot tell, and resumes.
     */
    private CsvCursor.Version stillTheFile(Path file, CsvCursor.Version read, long consumed) {
      CsvCursor.Version now = fingerprinted(file);
      if (now == null || now.sha256() == null) return read;
      if (read == null || read.sha256() == null) return now;
      // its first bytes after the whole: swapped between the two, it is refused, never taken for the one that grew
      if (read.sha256().equals(now.size() == read.size() ? now.sha256() : sha256(file, read.size()))) return now;
      throw new ConnectorException("csv-file: " + root.named(file) + " was replaced while this run was reading it: "
          + consumed + " rows were read before that was seen, and going on would leave rows of the new file unread. "
          + "The next run reads it from its first row.");
    }

    /** How many times a run reads a growing file again before it gives up: its producer may never stop. */
    private static final int LOOKS = 3;

    private ConnectorException stillWritten(Path file) {
      return new ConnectorException("csv-file: " + root.named(file) + " was still being written each time this run read it to"
          + " its end, and the files after it wait. Write it under a name the glob does not match, then rename it; then run"
          + " again.");
    }

    /** {@code file} as it stands, with its content's fingerprint; null when it cannot be stated. */
    private CsvCursor.Version fingerprinted(Path file) {
      ContentKey now = ContentKey.of(file);
      if (now != null) return new CsvCursor.Version(now.size(), now.lastModified(), null, contentHash(now));
      FileDescriptor stat = describe(file);
      return stat == null ? null : CsvCursor.Version.of(stat, sha256(file, stat.size()));
    }

    /**
     * The file's SHA-256 (#1452), kept for the run under its {@link ContentKey}: an unchanged file is hashed once per
     * run, not once per chunk.
     */
    private String contentHash(Path file) {
      ContentKey identity = ContentKey.of(file);
      return identity == null ? sha256(file, Long.MAX_VALUE) : contentHash(identity);
    }

    private String contentHash(ContentKey file) {
      return scope.resource(file, () -> new Kept<>(sha256(Path.of(file.path()), file.size()))).value();
    }

    private ConnectorCursor wrap(CsvCursor out) {
      ObjectNode n = (ObjectNode) M.valueToTree(out);
      n.put("type", "CsvFile");
      return new ConnectorCursor(n, Instant.now());
    }
  }
}

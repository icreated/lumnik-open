package io.lumnik.hub.connector.jdbc;

import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.writer.WallClockTimestamp;
import io.lumnik.hub.connector.api.ConnectorType;
import io.lumnik.hub.connector.api.ItemReader;
import io.lumnik.hub.connector.api.ItemWriter;
import io.lumnik.hub.connector.api.helpers.Configs;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.connector.api.types.*;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.KeyValueException;
import io.lumnik.hub.connector.mapping.Infinity;
import io.lumnik.hub.connector.secret.SecretRefs;
import io.lumnik.jdbc.spi.JdbcDialect;
import io.lumnik.hub.connector.jdbc.dialect.JdbcDialectRegistry;
import io.lumnik.hub.connector.mapping.MappingEngine;
import io.lumnik.hub.connector.mapping.Lookback;
import io.lumnik.hub.connector.mapping.Zones;
import io.lumnik.hub.connector.mapping.spec.ErrorPolicy;
import io.lumnik.hub.connector.mapping.spec.HookInvocation;
import io.lumnik.hub.connector.mapping.spec.MappingSpec;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.MapColumnsRules;
import io.lumnik.hub.connector.mapping.writer.DynamicTableWriter;
import io.lumnik.hub.connector.mapping.writer.SourceKeyIndex;
import io.lumnik.hub.connector.registry.ConnectorTypeId;
import io.lumnik.hub.sql.SqlIdentifiers;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import java.util.*;
import java.util.function.UnaryOperator;

@ConnectorTypeId(JdbcConnectorType.TYPE_ID)
@ApplicationScoped
public class JdbcConnectorType implements ConnectorType {

  private static final Logger LOG = Logger.getLogger(JdbcConnectorType.class);

  public static final String TYPE_ID = "jdbc-generic";

  private static final ObjectMapper MAPPER = Mappers.writing().build();

  @Inject JdbcDialectRegistry dialectRegistry;
  @Inject HikariPoolRegistry  poolRegistry;
  @Inject MappingEngine       mappingEngine;
  @Inject SourceKeyIndex      keyIndex;
  @Inject SecretRefs          secrets;

  @Override public String id() { return TYPE_ID; }

  @Override
  public WritePerformanceProfile defaultWriteProfile() { return new WritePerformanceProfile.Safe(); }

  @Override
  public Set<TriggerMode> supportedTriggerModes() {
    return Set.of(TriggerMode.MANUAL, TriggerMode.POLL);
  }

  @Override
  public void validateConfig(Map<String, Object> config) {
    // Unified endpoint config keys (connection url/user merged in by the engine).
    Configs.requireString(config, "url");
    Configs.requireString(config, "user");
    // dialect is optional in the manifest — explicit, else inferred from the JDBC url.
    resolveDialectId(config);
    Configs.requireString(config, "schema");
    // Mirrors dumpSpec's refusal below. What keeps `lm apply` from accepting such a manifest is
    // SourceBlockValidator.perTableDef(), not these lines: nothing on the jdbc path calls validateConfig.
    requirePlainIdentifier("name", Configs.requireString(config, "name"));
    if (config.get("target") != null) requirePlainIdentifier("target", String.valueOf(config.get("target")));
    String mode = Configs.requireString(config, "mode");
    if (!Set.of("watermark", "full").contains(mode))
      throw new ConfigValidationException("mode must be 'watermark' or 'full'");
    if ("watermark".equals(mode)) Configs.requireString(config, "watermark_column");
    Object pk = config.get("pk_columns");
    if (!(pk instanceof List<?> l) || l.isEmpty())
      throw new ConfigValidationException("pk_columns must be a non-empty list");
    // Dead knob, refused (decision #286): no execution code ever read chunk_size — the engine
    // always reads defaultChunkSize() = 500. Same rule as JdbcConnectorValidator.
    if (config.containsKey("chunk_size"))
      throw new ConfigValidationException(
          "chunk_size is not a knob — jdbc chunking is fixed at 500 rows per read; remove it");
    validateRename(readRename(config));
  }

  /** The database, the table and the hub table; a user, a password or a driver setting reaches the same rows. */
  @Override
  public Map<String, Object> place(Map<String, Object> config, String method, String path, UnaryOperator<String> secrets) {
    Map<String, Object> place = new HashMap<>();
    if (config.get("url") instanceof String url) place.put("url", database(url));
    place.put("schema", config.get("schema"));
    place.put("name", config.get("name"));
    place.put("target", hubName(config));
    return place;
  }

  /**
   * The url without its settings, nor the user Oracle's thin driver takes before the {@code @}, whose password may hold a
   * {@code ?}: {@code jdbc:oracle:thin:u/p@…}. Elsewhere an {@code @} belongs to the address.
   */
  static String database(String url) {
    String thin = "jdbc:oracle:thin:";
    int at = url.startsWith(thin) ? url.indexOf('@') : -1;
    String address = at < 0 ? url : thin + url.substring(at + 1);
    int settings = address.indexOf('?');
    return settings < 0 ? address : address.substring(0, settings);
  }

  private static void requirePlainIdentifier(String key, String value) {
    if (!SqlIdentifiers.isPlainIdentifier(value)) {
      throw new ConfigValidationException("config key '" + key
          + "' must be a plain identifier (letters, digits, underscore; not starting with a digit): " + value);
    }
  }

  /**
   * Everything both the reader and the run-start probe need from one endpoint's config, read once.
   * Two copies of this extraction is how they drift: the probe would measure a ceiling over a key
   * layout the reader does not page on, and the reader would (rightly) ignore it.
   */
  private record Wiring(String url, String user, String password, String dialectId, String schema,
                        String table, String watermark, List<String> pk, JdbcChunkReader.Mode mode,
                        JdbcDialect dialect, ZoneId zone, Duration lookback) {

    List<String> keyColumns() {
      return JdbcQueryBuilder.keyColumns(watermark, pk, mode.forQuery());
    }
  }

  private Wiring wiringOf(ConnectorContext ctx) {
    String dialectId = resolveDialectId(ctx.config());
    String modeStr   = ctx.configValue("mode", String.class);
    @SuppressWarnings("unchecked")
    List<String> pk = (List<String>) ctx.config().get("pk_columns");
    // Password comes from a Basic credential.
    // EffectiveConfig stamps "_credentialId" into the config map from Connector.credentialId
    // when a credential is attached — last, so no endpoint overlay can steer it.
    return new Wiring(
        ctx.configValue("url",    String.class),
        ctx.configValue("user",   String.class),
        resolvePassword(ctx),
        dialectId,
        ctx.configValue("schema", String.class),
        ctx.configValue("name",   String.class),
        ctx.configValue("watermark_column", String.class, null),
        pk,
        "full".equals(modeStr) ? JdbcChunkReader.Mode.FULL : JdbcChunkReader.Mode.WATERMARK,
        dialectRegistry.resolve(dialectId),
        // The zone the source's naive times were written in (#1328).
        Zones.orUtc(ctx.configValue("zone", String.class, null)),
        Objects.requireNonNullElse(Lookback.parse("lookback", ctx.config().get("lookback")),
            JdbcChunkReader.DEFAULT_LOOKBACK));
  }

  @Override
  public ItemReader<?> reader(ConnectorContext ctx) {
    Wiring w = wiringOf(ctx);
    return new JdbcChunkReader(w.url(), w.user(), w.password(), w.dialectId(), w.schema(), w.table(),
        w.watermark(), w.pk(), w.mode(), w.dialect(), poolRegistry, w.zone(), w.lookback());
  }

  /**
   * The greatest key row the table holds right now: the target this run drains to.
   *
   * <p>One query, before the first chunk. Without it a run against a table receiving inserts pages
   * on {@code (keys) > (last)} for as long as the writers keep writing — it ends when THEY pause,
   * which on a busy table is never, so the run row stays Running and every scheduled slot behind it
   * is skipped by the per-endpoint advisory lock. The same shape kafka had, found by asking who else
   * paged without a ceiling.
   *
   * <p>Nothing is reported as lost at start: jdbc's twin of a deleted-underneath cursor is a cursor
   * this reader declares foreign, and that restarts the table and re-reads everything — {@code
   * _row_hash} dedup absorbs it, so nothing is missed and the run is not partial. jdbc takes the
   * ceiling, not the status.
   */
  @Override
  public RunStart runStart(ConnectorContext ctx, ConnectorCursor cursorIn) {
    Wiring w = wiringOf(ctx);
    if (w.mode() == JdbcChunkReader.Mode.WATERMARK && w.watermark() == null) {
      return RunStart.none();   // refused on the first chunk, with the reader's own sentence
    }
    String probe = new JdbcQueryBuilder(w.dialect())
        .buildCeilingProbe(w.schema(), w.table(), w.watermark(), w.pk(), w.mode().forQuery());
    Instant began = ctx.clock().instant();
    try (Connection conn = poolRegistry.acquire(w.url(), w.user(), w.password(), ctx.tenantId(), w.dialect())
             .getConnection();
         PreparedStatement ps = conn.prepareStatement(probe);
         ResultSet rs = ps.executeQuery()) {
      List<String> keys = w.keyColumns();
      List<Object> values = new ArrayList<>(keys.size());
      // Read as the rows are, every digit (#2607): a time key as the driver's java.sql.Time, to the millisecond,
      // was a ceiling below a row the table held.
      if (rs.next()) for (int i = 1; i <= keys.size(); i++) {
        Object value = w.dialect().readColumn(rs, i);
        values.add(value instanceof LocalDateTime clock ? WallClockTimestamp.digits(clock) : value);
      }
      refuseUnusableKeys(conn, rs.getMetaData(), w, values, cursorIn);
      // An empty table has no ceiling, and needs none: the first chunk reads nothing and the run
      // completes. Returning a ceiling of NULLs would instead make every row unreadable.
      if (values.isEmpty()) return RunStart.none();
      return new RunStart(new JdbcRunBound(keys, values, began), List.of());
    } catch (SQLException | RuntimeException e) {
      // A connection-class failure (SQLSTATE 08…) is the one the READER cannot survive either: no
      // pool hands out a connection to a database that is down, so degrading to an unbounded run
      // only buys a second connect timeout for the same sentence — #486's shape, on the other type
      // that measures a target. Everything else keeps the forgiving path: a probe that fails on
      // permissions or on a missing column says nothing certain about the reader's own query.
      JdbcUnreachable.refuse(w.schema() + "." + w.table(), w.dialect(), e);
      if (e instanceof RuntimeException r) throw r;
      // A provider refusing a key's type (JdbcDialect.readColumn) names the column and the type: its words, as the
      // reader gives them.
      if (e instanceof SQLFeatureNotSupportedException refused)
        throw new RuntimeException("measuring the run's target on " + w.schema() + "." + w.table() + ": "
            + refused.getMessage(), e);
      throw new RuntimeException(
          Jdbc.failureText("measuring the run's target on " + w.schema() + "." + w.table(), e), e);
    }
  }

  /**
   * Refuses a source no run can go on from (#2722). {@code greatest}, its greatest key (empty: no row), says it at no
   * cost: a NULL sorts above every value there, and so does an infinite watermark. A read from the start reads the whole
   * source anyway: there, each later key column that may be NULL is looked up too, because an empty one deep in a
   * composite key is neither the greatest nor always read.
   */
  private static void refuseUnusableKeys(Connection conn, ResultSetMetaData columns, Wiring w, List<Object> greatest,
                                         ConnectorCursor cursor) throws SQLException {
    String table = w.schema() + "." + w.table();
    List<String> keys = w.keyColumns();
    for (int i = 0; i < keys.size(); i++) {
      Optional<String> why = w.dialect().notPageable(columns, i + 1);
      if (why.isPresent()) throw KeyValueException.notPageable(table, keys.get(i), why.get());
    }
    String watermark = JdbcChunkReader.cursorColumn(w.mode(), w.watermark());
    int first = watermark.isEmpty() ? 0 : 1;   // the watermark leads; a row without one is read, never resumed from (#1921)
    if (first == 1 && !greatest.isEmpty() && Infinity.after(greatest.getFirst())) {
      throw KeyValueException.infiniteWatermark(table, watermark);
    }
    for (int i = first; i < greatest.size(); i++) {
      if (greatest.get(i) == null) throw KeyValueException.missing(table, List.of(w.pk().get(i - first)));
    }
    if (JdbcCursor.fromConnectorCursor(cursor).resumableBy(watermark, w.pk())) return;
    // a full scan's first key column leads the order: the greatest has just answered for it
    for (int i = first == 0 ? 1 : 0; i < w.pk().size(); i++) {
      String column = w.pk().get(i);
      if (columns.isNullable(first + i + 1) != ResultSetMetaData.columnNoNulls && holdsNull(conn, w, column)) {
        throw KeyValueException.missing(table, List.of(column));
      }
    }
  }

  /** Whether some row has no value in {@code column}; false when the source would not say: the run keeps its target. */
  private static boolean holdsNull(Connection conn, Wiring w, String column) {
    try {
      return Jdbc.exists(conn, "looking for an empty " + column,
          new JdbcQueryBuilder(w.dialect()).buildNullKeyProbe(w.schema(), w.table(), column), _ -> { });
    } catch (RuntimeException e) {
      LOG.warnf("%s.%s: %s", w.schema(), w.table(), e.getMessage());
      return false;
    }
  }

  /**
   * Persists the read rows 1:1 into the hub table {@code connector.t_<name>} (auto-schema:
   * columns inferred from the source rows). Without this the engine would only count reads.
   * Writes go through {@link MappingEngine} → {@code MultiTargetWriter} → {@code DynamicTableWriter}
   * (RLS + tenant_id + lineage columns), the same machinery csv/rest use.
   */
  @Override
  public ItemWriter<?> writer(ConnectorContext ctx) {
    Map<String, String> rename = readRename(ctx.config());
    MappingSpec spec = dumpSpec(ctx.config(), rename);
    // A promoted column joins the row before the mapping sees it (#2120): a rename reads only source columns.
    List<JdbcPromote.Entry> promote = JdbcPromote.entries(ctx.config());
    JdbcPromote.checkRename(MAPPER.valueToTree(ctx.config().getOrDefault("promote", List.of())),
        MAPPER.valueToTree(rename), "rename").stream().findFirst().ifPresent(e -> {
      throw new ConfigValidationException("config key '" + e.path() + "' " + e.message());
    });
    Map<String, String> promotedHints = JdbcPromote.typeHints(promote);
    // Built through MappingEngine.itemWriter — the seam that reaches the ItemWriter.prepare hook
    // (a bare write-only lambda cannot override it). dumpSpec is Table-only today (no rag target),
    // so this has no observable effect yet, but any future rag-target support in dumpSpec hoists
    // its embedding for free through this same seam.
    return JdbcPromote.promoting(promote, mappingEngine.itemWriter(spec, c -> {
      // The reader stashes the source's declared column types on the shared context config
      // (see JdbcChunkReader); they authoritatively type all-NULL-sampled columns at DDL time.
      @SuppressWarnings("unchecked")
      Map<String, String> typeHints =
          (Map<String, String>) c.config().getOrDefault(JdbcChunkReader.SOURCE_COLUMN_TYPES_KEY, Map.of());
      if (!promotedHints.isEmpty()) {
        typeHints = new LinkedHashMap<>(typeHints);
        typeHints.putAll(promotedHints);
      }
      // The map-columns row hook (see dumpSpec) renames a row's keys BEFORE DynamicTableWriter
      // sees it, so SchemaInferrer looks the hint up by the POST-rename name — translate the
      // hint map's keys the same way, or a renamed column's hint never matches.
      return renameHintKeys(typeHints, rename);
    }));
  }

  /**
   * The hub table moves to one row per key at the first run after #1196 even when that run writes no row —
   * a watermark run usually reads nothing, its cursor past every row. A run that wrote rows has moved it
   * already, and this finds the index in place.
   */
  @Override
  public StreamEnd endOfStream(ConnectorContext ctx) {
    MappingSpec spec = dumpSpec(ctx.config(), readRename(ctx.config()));
    return new StreamEnd.Removed(keyIndex.ensure(spec.targets().table(), spec.id(), ctx.tenantId(), ctx.runId()));
  }

  @SuppressWarnings("unchecked")
  private static MappingSpec dumpSpec(Map<String, Object> config, Map<String, String> rename) {
    return dumpSpec(hubName(config), (List<String>) config.get("pk_columns"), parseIndexes(config), rename);
  }

  /**
   * Translates {@code hints}' keys through {@code rename} (source column name → hub column
   * name), so a type hint declared for a source column follows it to its renamed hub name. See
   * {@link #writer}: {@link io.lumnik.hub.connector.mapping.writer.SchemaInferrer} looks hints up
   * by the column name it actually sees, which is the POST-rename name.
   */
  static Map<String, String> renameHintKeys(Map<String, String> hints, Map<String, String> rename) {
    if (rename.isEmpty() || hints.isEmpty()) return hints;
    Map<String, String> out = new LinkedHashMap<>(hints.size());
    hints.forEach((col, type) -> out.put(rename.getOrDefault(col, col), type));
    return out;
  }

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

  /** The hub table's name: {@code target} when the manifest declares one (#1199), else the source table's. */
  public static String hubName(Map<String, Object> config) {
    return config.get("target") instanceof String target ? target : (String) config.get("name");
  }

  /**
   * 1:1 dump mapping: one Table target {@code connector.t_<table>} (auto-schema), plus — when
   * {@code rename} is non-empty — one {@code map-columns} row hook translating source column
   * names before the write, so a source column that collides with a hub system column
   * (see {@link DynamicTableWriter#SYSTEM_COLUMNS}) can be renamed instead of refused. Only
   * {@code rename} is exposed on this path, never {@code map-columns}' {@code drop}: a jdbc
   * dump promises 1:1, and dropping a column is a mapping decision, not a connection one.
   *
   * <p>{@link #validateRename} is re-run here, not merely in {@link #validateConfig}: like the
   * {@code name}-identifier check below, {@code validateConfig} has no production caller for
   * jdbc-generic ({@code ChunkExecutor} builds the reader/writer straight off {@code type.reader()}
   * / {@code type.writer()}) — this method is the one the run path actually reaches, via
   * {@link #writer(ConnectorContext)}, so it is the one that must refuse a bad rename before it
   * reaches {@link io.lumnik.hub.connector.mapping.hooks.row.MapColumnsHook}, where a
   * two-sources-one-target collision would silently drop a column's values forever.
   *
   * <p>{@code pk} is the source's declared key, {@code pk_columns}, under its hub names: the table holds
   * one row per key, so a changed source row replaces its previous version (#1196).
   */
  static MappingSpec dumpSpec(String table, List<String> pk, List<MappingTarget.Index> indexes,
                              Map<String, String> rename) {
    // DDL-injection boundary (layer 2, alongside the escaping fix in RlsDdl): `table` is prefixed
    // with `t_` and handed straight to DDL that DynamicTableWriter executes on the BYPASSRLS admin
    // datasource, so refuse anything that is not a plain identifier before that happens.
    if (!SqlIdentifiers.isPlainIdentifier(table)) {
      throw new ConfigValidationException(
          "config key 'name' (or its 'target') must be a plain identifier "
          + "(letters, digits, underscore; not starting with a digit): " + table);
    }
    validateRename(rename);
    List<String> key = pk.stream().map(col -> rename.getOrDefault(col, col)).toList();
    MappingTarget.Table tbl = new MappingTarget.Table(
        "connector", "t_" + table, /* autoSchema */ true,
        MappingTarget.OnConflict.SKIP, indexes, false, key);
    MappingTarget target = new MappingTarget(null, tbl, null, null);
    List<HookInvocation> rowHooks = List.of();
    if (!rename.isEmpty()) {
      ObjectNode params = MAPPER.createObjectNode();
      ObjectNode renameNode = params.putObject("rename");
      rename.forEach(renameNode::put);
      rowHooks = List.of(new HookInvocation("map-columns", params));
    }
    return new MappingSpec(
        "jdbc:" + table, 1, target, MappingSpec.StreamMode.STREAM,
        "1:1 dump of " + table,
        List.of(), rowHooks, List.of(), ErrorPolicy.soft());
  }

  /**
   * Refuses a {@code rename} the hub cannot honour. The rules are {@link MapColumnsRules}; this
   * door throws on the FIRST violation, where the two apply-time doors accumulate all of them.
   *
   * <p>The one thing local to here: a source column that happens to BE a system column is not an
   * error — resolving exactly that collision is what this knob exists for. Only a rename INTO one
   * is refused.
   */
  static void validateRename(Map<String, ?> rename) {
    // The rule takes a node; this door is the one that has a Map, so it converts here rather
    // than making the shared rule carry two shapes of the same loop.
    var violations = MapColumnsRules.checkRename(MAPPER.valueToTree(rename));
    if (!violations.isEmpty()) {
      var v = violations.get(0);
      throw new ConfigValidationException("config key '" + v.path() + "' " + v.reason());
    }
  }

  /**
   * Reads the {@code rename} config key: a map of source column name to hub column name (see
   * {@link #dumpSpec}). Absent → {@code Map.of()}. Present but not a map (e.g. a manifest author
   * wrote a list or a scalar) is a config error, not a silent no-op. A null value (a manifest
   * typo — {@code rename:\n  id:} — with a colon and nothing after it) is refused here, not
   * stringified: {@code String.valueOf(null)} would silently produce the literal column name
   * {@code "null"}, which is itself a valid plain identifier.
   */
  private static Map<String, String> readRename(Map<String, Object> config) {
    Object raw = config.get("rename");
    if (raw == null) return Map.of();
    if (!(raw instanceof Map<?, ?> m)) {
      throw new ConfigValidationException("config key 'rename' must be a map of source column name to hub column name");
    }
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<?, ?> e : m.entrySet()) {
      if (e.getValue() == null) {
        throw new ConfigValidationException(
            "config key 'rename." + e.getKey() + "' must not be null — a manifest column with a "
            + "colon and nothing after it is not a rename target");
      }
      out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
    }
    return out;
  }

  // -----------------------------------------------------------------------

  /**
   * Extracts the JDBC password from the context.
   *
   * <p>Three sources are supported (in priority order):
   * <ol>
   *   <li>{@code "_credentialId"} in config — a UUID written by {@link
   *       io.lumnik.hub.connector.domain.EffectiveConfig} from {@code Connector.credentialId}. Resolved via {@link io.lumnik.hub.connector.api.helpers.CredentialResolver}
   *       and cast to {@link ResolvedCredential.Basic} to extract the password.</li>
   *   <li>{@code "password"} in config — plain-text fallback for dev/test environments.</li>
   *   <li>{@code "password_env"} — a secret in the tenant's {@code lm secret} registry, through {@link SecretRefs} like
   *       every other {@code *_env} key; never the hub's environment (#2000), which holds the admin database password.</li>
   * </ol>
   */
  String resolvePassword(ConnectorContext ctx) {
    Object credId = ctx.config().get("_credentialId");
    if (credId != null && ctx.credentials() != null) {
      // Safe with no ambient transaction of our own: CredentialResolver opens its own. That
      // matters because runStart reaches this helper deliberately holding none, so its source probe
      // does not keep a pooled connection.
      ResolvedCredential cred = ctx.credentials().resolve(UUID.fromString(credId.toString()));
      if (cred instanceof ResolvedCredential.Basic b) return b.password();
      throw new ConfigValidationException(
          "jdbc-generic needs a username and password credential; this connector's credential is of another kind");
    }
    // Plain-text password in config (dev/test only).
    String pw = ctx.configValue("password", String.class, "");
    if (!pw.isEmpty()) return pw;
    // Declarative manifest: 'password_env' names the secret, so it is never committed in the manifest.
    Object envName = ctx.config().get("password_env");
    if (envName instanceof String e && !e.isBlank()) {
      String v = secrets.lookup(e);
      if (v != null && !v.isEmpty()) return v;
      throw new ConfigValidationException("password_env '" + e + "' is not in lm secret");
    }
    return "";
  }

  /**
   * Resolves the SQL dialect id through the registry: the explicit {@code "dialect"} config key when
   * present (any case, id or alias), otherwise inferred from the JDBC url — only when exactly one
   * installed provider accepts it. Keeps the declarative manifest's {@code connection} block minimal
   * (it need only carry {@code url}).
   */
  String resolveDialectId(Map<String, Object> config) {
    Object d = config.get("dialect");
    Object url = config.get("url");
    try {
      return dialectRegistry.resolveFor(url instanceof String u ? u : null,
          d instanceof String s ? s : null).id();
    } catch (IllegalArgumentException e) {
      throw new ConfigValidationException(e.getMessage());
    }
  }
}

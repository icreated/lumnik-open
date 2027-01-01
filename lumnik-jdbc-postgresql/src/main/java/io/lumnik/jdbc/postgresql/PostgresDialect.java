package io.lumnik.jdbc.postgresql;

import io.lumnik.jdbc.spi.ColumnDescriptor;
import io.lumnik.jdbc.spi.Comparison;
import io.lumnik.jdbc.spi.FkDescriptor;
import io.lumnik.jdbc.spi.JdbcDialect;
import io.lumnik.jdbc.spi.KeyComparison;
import jakarta.enterprise.context.ApplicationScoped;
import org.postgresql.Driver;
import org.postgresql.PGProperty;
import org.postgresql.jdbc.SslMode;
import org.postgresql.util.PSQLException;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.*;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

@ApplicationScoped
public class PostgresDialect implements JdbcDialect {

  private static final List<String> WATERMARK_PREFERENCES = List.of(
      "updated_at", "updated", "modified_at", "last_modified");

  private static final Set<String> TIMESTAMP_TYPES = Set.of(
      "TIMESTAMP", "TIMESTAMPTZ", "TIMESTAMP WITH TIME ZONE", "DATE");

  private static final Set<String> NUMERIC_TYPES = Set.of(
      "BIGINT", "INTEGER", "INT", "INT4", "INT8", "SMALLINT", "NUMERIC", "DECIMAL");

  /**
   * The properties a URL may set, as pgjdbc names them after parsing (its host, port and database included). Anything
   * else is refused by name: a new driver property is closed until it is read and listed here.
   */
  private static final Set<String> URL_PROPERTIES = Set.of(
      "PGHOST", "PGPORT", "PGDBNAME", "user", "password", "ssl", "sslmode", "targetServerType",
      "loadBalanceHosts", "hostRecheckSeconds", "ApplicationName", "currentSchema", "readOnly", "connectTimeout",
      "loginTimeout", "socketTimeout", "tcpKeepAlive", "defaultRowFetchSize", "prepareThreshold", "stringtype",
      "loggerLevel");   // a no-op since 42.7, and Testcontainers' URLs carry it; loggerFile, a path, is not listed

  @Override
  public String id() { return "postgres"; }

  @Override
  public Set<String> aliases() { return Set.of("postgresql"); }

  @Override
  public boolean acceptsUrl(String url) { return url != null && url.startsWith("jdbc:postgresql:"); }

  @Override
  public String driverClass() { return "org.postgresql.Driver"; }

  /**
   * Read by pgjdbc itself ({@link Driver#parseURL}), so the hosts judged are the ones it connects to: several in a
   * failover URL, {@code localhost} when the URL names none. A {@code service} is resolved from the hub's own files,
   * and is refused; so is any property outside {@link #URL_PROPERTIES} (a {@code socketFactory}, a file, a class, a
   * ticket of the hub's), and a server check that would read the hub's CA (#2027).
   */
  @Override
  public List<String> connectHosts(String url) {
    // A service is read from the hub's own pg_service.conf — its host, its settings: the hub's files, not the URL
    // (#2000). Read off the URL itself: the driver resolves it while parsing and drops the name.
    if (url != null && url.indexOf('?') >= 0
        && Arrays.stream(url.substring(url.indexOf('?') + 1).split("&"))
            .anyMatch(pair -> pair.split("=", 2)[0].equals(PGProperty.SERVICE.getName()))) {
      throw new IllegalArgumentException("it names a service, which the hub's own files would resolve");
    }
    Properties read;
    try {
      // A password in the defaults: without one, the parser reads the hub's ~/.pgpass, only to find the hosts.
      Properties defaults = new Properties();
      defaults.setProperty(PGProperty.PASSWORD.getName(), "");
      read = Driver.parseURL(url, defaults);
    } catch (RuntimeException driversOwn) {   // its message may quote the URL: a reason of ours instead
      throw new IllegalArgumentException("the driver does not read it");
    }
    if (read == null) throw new IllegalArgumentException("the driver does not read it");
    // Only what reaches the tenant's server: a file, a class or a ticket of the hub's is never the URL's to name (#2027).
    for (String name : new TreeSet<>(read.stringPropertyNames())) {
      if (!URL_PROPERTIES.contains(name)) {
        // Named only when the driver knows it: a token pgjdbc kept whole may be a piece of a password.
        throw new IllegalArgumentException("it sets " + (PGProperty.forName(name) != null ? name : "a parameter")
            + ", which the hub does not take");
      }
    }
    try {
      // Verifying the server reads a CA: the hub's own ~/.postgresql/root.crt, as nothing else can name one yet.
      if (SslMode.of(read).verifyCertificate()) {
        throw new IllegalArgumentException("it asks to verify the server's certificate, which needs a CA the hub cannot take yet");
      }
    } catch (PSQLException invalidMode) {
      throw new IllegalArgumentException("its sslmode is not one the driver reads");
    }

    String hosts = read.getProperty(PGProperty.PG_HOST.getName());
    if (hosts == null || hosts.isBlank()) throw new IllegalArgumentException("it names no host");
    return List.of(hosts.split(","));
  }

  /**
   * What the driver would otherwise take from the hub (#2027): its client certificate and key, a CA, under
   * {@code ~/.postgresql} — empty means none, never the default file; its Kerberos tickets, by GSS or SSPI.
   */
  @Override
  public Map<String, String> isolationProperties() {
    return Map.of(
        PGProperty.SSL_CERT.getName(), "",
        PGProperty.SSL_KEY.getName(), "",
        PGProperty.SSL_ROOT_CERT.getName(), "",
        PGProperty.GSS_ENC_MODE.getName(), "disable",
        PGProperty.JAAS_LOGIN.getName(), "false",
        PGProperty.REQUIRE_AUTH.getName(), "!gss,!sspi");
  }

  /**
   * pgjdbc's own properties, in seconds: {@code connectTimeout}, {@code loginTimeout}, {@code socketTimeout}; and the
   * sockets that notice a connection the network dropped ({@link KeepAliveSocketFactory}).
   */
  @Override
  public Map<String, String> timeoutProperties(Duration connect, Optional<Duration> read) {
    Map<String, String> p = new HashMap<>();
    p.put(PGProperty.CONNECT_TIMEOUT.getName(), String.valueOf(connect.toSeconds()));
    p.put(PGProperty.LOGIN_TIMEOUT.getName(), String.valueOf(connect.toSeconds()));
    p.put(PGProperty.TCP_KEEP_ALIVE.getName(), "true");
    p.put(PGProperty.SOCKET_FACTORY.getName(), KeepAliveSocketFactory.class.getName());
    read.ifPresent(r -> p.put(PGProperty.SOCKET_TIMEOUT.getName(), String.valueOf(r.toSeconds())));
    return p;
  }

  /**
   * The server looks every second whether its client is still there (#2875): a query that sorts or aggregates sends nothing
   * before its end, so a cancelled run, a stopped hub or a lost one left it running to that end, holding its locks. Since
   * PostgreSQL 14, on Linux. A value somebody gave, for the server, the database or the user, stands, 0 too: only the
   * server's own default is changed. By {@code SET}, which any user may, where {@code set_config} is a function its owner may
   * have revoked.
   */
  @Override
  public Optional<String> optionalSessionSql() {
    return Optional.of("DO $$ BEGIN IF pg_catalog.version() ~* 'linux' AND EXISTS (SELECT 1 FROM pg_catalog.pg_settings "
        + "WHERE name = 'client_connection_check_interval' AND source = 'default') "
        + "THEN SET client_connection_check_interval = '1s'; END IF; END $$");
  }

  @Override
  public List<String> defaultSkipPatterns() {
    return List.of("pg_*", "information_schema*", "t_*");
  }

  @Override
  public KeyComparison keyComparison(List<String> quotedColumns, Comparison comparison) {
    String op = comparison == Comparison.GREATER_THAN ? ">" : "<=";
    String marks = String.join(", ", Collections.nCopies(quotedColumns.size(), "?"));
    return new KeyComparison(
        "(" + String.join(", ", quotedColumns) + ") " + op + " (" + marks + ")",
        IntStream.range(0, quotedColumns.size()).boxed().toList());
  }

  @Override
  public String limitClause(int limit) { return "LIMIT " + limit; }

  @Override
  public String quoteIdentifier(String identifier) {
    if (identifier == null || identifier.isEmpty())
      throw new IllegalArgumentException("identifier must not be null or blank");
    return "\"" + identifier.replace("\"", "\"\"") + "\"";
  }

  @Override
  public Optional<String> inferWatermarkColumn(List<ColumnDescriptor> columns, List<String> pk) {
    Map<String, ColumnDescriptor> byName = new LinkedHashMap<>();
    for (ColumnDescriptor c : columns) byName.put(c.name().toLowerCase(Locale.ROOT), c);

    for (String pref : WATERMARK_PREFERENCES) {
      if (byName.containsKey(pref)) return Optional.of(byName.get(pref).name());
    }
    for (ColumnDescriptor c : columns) {
      if (TIMESTAMP_TYPES.contains(c.jdbcType().toUpperCase(Locale.ROOT))) {
        return Optional.of(c.name());
      }
    }
    if (pk.size() == 1) {
      ColumnDescriptor pkCol = byName.get(pk.get(0).toLowerCase(Locale.ROOT));
      if (pkCol != null && NUMERIC_TYPES.contains(pkCol.jdbcType().toUpperCase(Locale.ROOT))) {
        return Optional.of(pkCol.name());
      }
    }
    return Optional.empty();
  }

  @Override
  public List<String> listTables(Connection conn, String schema) throws SQLException {
    return listRelations(conn, schema, "BASE TABLE");
  }

  @Override
  public List<String> listViews(Connection conn, String schema) throws SQLException {
    return listRelations(conn, schema, "VIEW");
  }

  private static List<String> listRelations(Connection conn, String schema, String tableType) throws SQLException {
    String sql = "SELECT table_name FROM information_schema.tables " +
                 "WHERE table_schema = ? AND table_type = ? " +
                 "ORDER BY table_name";
    List<String> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, schema);
      ps.setString(2, tableType);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) out.add(rs.getString(1));
      }
    }
    return out;
  }

  @Override
  public List<ColumnDescriptor> listColumns(Connection conn, String schema, String table)
      throws SQLException {
    String sql = "SELECT column_name, data_type, " +
                 "       COALESCE(character_maximum_length, numeric_precision, 0) AS size, " +
                 "       is_nullable " +
                 "FROM information_schema.columns " +
                 "WHERE table_schema = ? AND table_name = ? " +
                 "ORDER BY ordinal_position";
    List<ColumnDescriptor> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, schema);
      ps.setString(2, table);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new ColumnDescriptor(
              rs.getString(1),
              rs.getString(2).toUpperCase(Locale.ROOT).replace(" WITH TIME ZONE", "TZ"),
              rs.getInt(3),
              "YES".equalsIgnoreCase(rs.getString(4))));
        }
      }
    }
    return out;
  }

  @Override
  public List<FkDescriptor> listForeignKeys(Connection conn, String schema, String table)
      throws SQLException {
    List<FkDescriptor> out = new ArrayList<>();
    try (ResultSet rs = conn.getMetaData().getImportedKeys(null, schema, table)) {
      while (rs.next()) {
        out.add(new FkDescriptor(
            rs.getString("FKCOLUMN_NAME"),
            rs.getString("PKTABLE_SCHEM"),
            rs.getString("PKTABLE_NAME"),
            rs.getString("PKCOLUMN_NAME")));
      }
    }
    return out;
  }

  @Override
  public List<String> listPrimaryKey(Connection conn, String schema, String table)
      throws SQLException {
    List<String> cols = new ArrayList<>();
    try (ResultSet rs = conn.getMetaData().getPrimaryKeys(null, schema, table)) {
      List<Object[]> rows = new ArrayList<>();
      while (rs.next()) rows.add(new Object[]{rs.getShort("KEY_SEQ"), rs.getString("COLUMN_NAME")});
      rows.sort((a, b) -> Short.compare((Short) a[0], (Short) b[0]));
      for (Object[] r : rows) cols.add((String) r[1]);
    }
    return cols;
  }

  @Override
  public boolean tableExists(Connection conn, String schema, String table) throws SQLException {
    String sql = "SELECT 1 FROM information_schema.tables " +
                 "WHERE table_schema = ? AND table_name = ? AND table_type = 'BASE TABLE'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, schema);
      ps.setString(2, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  @Override
  public long estimateRowCount(Connection conn, String schema, String table) throws SQLException {
    String sql = "SELECT COALESCE(reltuples::bigint, 0) " +
                 "FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
                 "WHERE n.nspname = ? AND c.relname = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, schema);
      ps.setString(2, table);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) return rs.getLong(1);
      }
    }
    return 0L;
  }

  /**
   * pgJDBC reports {@code timestamp} and {@code timestamptz} with the same code, {@code
   * Types.TIMESTAMP} — only the type name tells the wall-clock time from the instant (#1093,
   * measured with pgJDBC 42.7.8).
   */
  @Override
  public boolean isWallClock(ResultSetMetaData md, int index) throws SQLException {
    return "timestamp".equals(md.getColumnTypeName(index));
  }

  /**
   * A {@code time} as a {@link LocalTime} and a {@code timetz} as an {@link OffsetTime}, every digit: pgJDBC's
   * {@code getObject} reads both as a {@code java.sql.Time}, to the millisecond, a timetz moved into the JVM's zone
   * (#2601). pgJDBC reads 24:00 as {@code LocalTime.MAX}. A {@code timestamp} as a {@link LocalDateTime}, its digits: the
   * driver's {@code Timestamp} is in the JVM's zone (#2877).
   *
   * <p>An array and an {@code xml} as PostgreSQL writes them ({@code {a,b}}): the driver hands an object of its own,
   * which no row can hold, and one such column made its whole table unreadable (#2723). A {@code money} by
   * {@link #money}: the driver cannot read one from 1,000 on (#2877).
   */
  @Override
  public Object readColumn(ResultSet rs, int index) throws SQLException {
    return switch (rs.getMetaData().getColumnTypeName(index)) {
      case "money" -> money(rs.getString(index));
      case "timestamp" -> timestamp(rs, index);
      case "time" -> rs.getObject(index, LocalTime.class);
      case "timetz" -> offsetTime(rs, index);
      case null, default -> {
        Object value = rs.getObject(index);
        yield value instanceof Array || value instanceof SQLXML ? rs.getString(index) : value;
      }
    };
  }

  /**
   * The amount of a {@code money} PostgreSQL writes with two decimals, whatever its symbol and its separators ({@code
   * -$1,234.50}, {@code 1 234,50 €}), as the driver reads one below 1,000: a {@code Double}, while that keeps every digit.
   * The text of any other, a yen or a dinar: which separator is the decimals' cannot be told there. A source writes all of
   * its amounts one way.
   */
  static Object money(String written) {
    if (written == null || !TWO_DECIMALS.matcher(written).matches()) return written;
    boolean negative = written.indexOf('-') >= 0 || written.indexOf('(') >= 0;
    BigDecimal amount = new BigDecimal(new BigInteger((negative ? "-" : "") + NOT_A_DIGIT.matcher(written).replaceAll("")), 2);
    double read = amount.doubleValue();
    return BigDecimal.valueOf(read).compareTo(amount) == 0 ? (Object) read : amount;
  }

  private static final Pattern TWO_DECIMALS = Pattern.compile("\\D*\\d.*?[.,]\\d\\d\\D*");
  private static final Pattern NOT_A_DIGIT = Pattern.compile("\\D");

  /** An infinite one stays the driver's own, which the hub knows. */
  private static Object timestamp(ResultSet rs, int index) throws SQLException {
    LocalDateTime clock = rs.getObject(index, LocalDateTime.class);
    return LocalDateTime.MAX.equals(clock) || LocalDateTime.MIN.equals(clock) ? rs.getObject(index) : clock;
  }

  /** What the hub keeps as text and PostgreSQL compares again as it sorts. A domain's type is the one beneath it. */
  private static final Set<String> PAGEABLE = Set.of("int2", "int4", "int8", "smallserial", "serial", "bigserial", "oid", "numeric",
      "float4", "float8", "bool", "text", "varchar", "bpchar", "char", "name", "date", "timestamp", "timestamptz", "time",
      "timetz", "uuid");

  @Override
  public Optional<String> notPageable(ResultSetMetaData md, int index) throws SQLException {
    String type = md.getColumnTypeName(index);
    return PAGEABLE.contains(type) ? Optional.empty() : Optional.of("the hub cannot go on from a value of its type, " + type
        + " — read the table through a view that gives the column as text, or declare other columns");
  }

  /**
   * A timetz at 24:00 is {@code LocalTime.MAX} at its own offset: pgJDBC reads it as {@code OffsetTime.MAX}, its
   * offset lost, which its text keeps ({@code 24:00:00+02}). A key at 24:00+02 is not one at 22:00+00, the same
   * instant: PostgreSQL orders them by offset (#2607). The text format is the pool's, {@link #readProperties}: in its
   * binary one, pgJDBC throws on 24:00 (measured with pgJDBC 42.7.14).
   */
  private static OffsetTime offsetTime(ResultSet rs, int index) throws SQLException {
    OffsetTime time = rs.getObject(index, OffsetTime.class);
    if (!OffsetTime.MAX.equals(time)) return time;
    return OffsetTime.of(LocalTime.MAX, ZoneOffset.of(rs.getString(index).substring("24:00:00".length())));
  }

  /**
   * The types read in pgJDBC's text format only. Its binary one, which it turns to once a pooled connection has run a
   * query a few times, loses a 24:00's offset (see {@link #offsetTime}), and has the driver write an array's text itself
   * ({@code {"a","b"}} for {@code {a,b}}): the same row would land otherwise (#2723). Every array it knows in binary.
   */
  @Override
  public Map<String, String> readProperties() {
    return Map.of(PGProperty.BINARY_TRANSFER_DISABLE.getName(), "TIMETZ,INT2_ARRAY,INT4_ARRAY,INT8_ARRAY,OID_ARRAY,"
        + "FLOAT4_ARRAY,FLOAT8_ARRAY,TEXT_ARRAY,VARCHAR_ARRAY,BYTEA_ARRAY");
  }
}

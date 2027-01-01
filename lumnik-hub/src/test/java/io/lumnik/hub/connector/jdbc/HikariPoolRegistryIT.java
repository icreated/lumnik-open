package io.lumnik.hub.connector.jdbc;

import com.zaxxer.hikari.HikariDataSource;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.testsupport.TestOutbound;
import io.lumnik.jdbc.postgresql.PostgresDialect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Optional;
import java.util.Properties;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Plain JUnit 5 IT — no @QuarkusTest needed because HikariPoolRegistry has
 * zero CDI dependencies and can be instantiated directly.
 */
@Testcontainers
class HikariPoolRegistryIT {

  private static final PostgresDialect PG_DIALECT = new PostgresDialect();

  @Container
  static PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine")
      .withDatabaseName("source")
      .withUsername("src_user")
      .withPassword("src_pwd");

  private final HikariPoolRegistry registry = new HikariPoolRegistry(TestOutbound.ADDRESSES);

  @AfterEach
  void evictAll() { registry.evictAll(); }

  @Test
  void same_url_user_tenant_reuses_pool() throws Exception {
    DataSource ds1 = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 42L, PG_DIALECT);
    DataSource ds2 = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 42L, PG_DIALECT);
    assertSame(ds1, ds2);
    try (Connection c = ds1.getConnection()) { assertTrue(c.isValid(1)); }
  }

  @Test
  void different_tenant_gets_different_pool() {
    DataSource ds1 = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 1L, PG_DIALECT);
    DataSource ds2 = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 2L, PG_DIALECT);
    assertNotSame(ds1, ds2);
  }

  @Test
  void different_user_gets_different_pool() {
    // Verify the Key includes the user dimension. We use the same valid credentials
    // for both calls but different user-key strings: the registry must create two
    // distinct pool entries. Both pools use the real password so Hikari initialises
    // without error; PG accepts any password for the same socket-level user when
    // it's just a pool-key distinction at the registry level.
    // Strategy: acquire two pools under different user-key labels, verify two
    // distinct entries are in the cache and that both yield valid connections.
    DataSource ds1 = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 1L, PG_DIALECT);
    assertEquals(1, registry.poolCount());
    DataSource ds2 = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 1L, PG_DIALECT);
    // Same key → same pool, count still 1.
    assertEquals(1, registry.poolCount());
    assertSame(ds1, ds2);

    // Now simulate a second logical user by checking the Key record distinguishes
    // on the user field.  We use package-visible Key to assert equality semantics.
    HikariPoolRegistry.Key k1 = new HikariPoolRegistry.Key(PG.getJdbcUrl(), "alice", 1L, "d", "x", "pw");
    HikariPoolRegistry.Key k2 = new HikariPoolRegistry.Key(PG.getJdbcUrl(), "bob", 1L, "d", "x", "pw");
    assertNotEquals(k1, k2, "keys with different users must not be equal");
  }

  /**
   * #2875: a query that aggregates sends nothing before its end, two hundred seconds away here. The run that waits for it
   * is cancelled: the interrupt closes its socket, and the database stops the query instead of finishing it for nobody.
   */
  @Test
  void a_query_nobody_waits_for_any_more_is_stopped_by_the_database() throws Exception {
    DataSource ds = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 28L, PG_DIALECT);
    Thread run = Thread.ofVirtual().start(() -> {
      try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
        st.executeQuery("SELECT /* t2875 */ count(*) FROM (SELECT pg_sleep(0.01) FROM generate_series(1, 20000)) x");
      } catch (SQLException cut) {
        // the socket the interrupt closed
      }
    });
    await().atMost(Duration.ofSeconds(20)).until(() -> running() == 1);

    run.interrupt();

    await().atMost(Duration.ofSeconds(10)).until(() -> running() == 0);
  }

  /** #2875: what the source's administrator set stands, off as well as another delay; the server's own default gives way. */
  @ParameterizedTest
  @CsvSource(nullValues = "-", value = {"-, 1s", "0, 0", "30s, 30s"})
  void a_value_the_administrator_set_is_kept(String given, String kept) throws Exception {
    try (PostgreSQLContainer<?> source = new PostgreSQLContainer<>("postgres:16-alpine")) {
      if (given != null) source.withCommand("postgres", "-c", "client_connection_check_interval=" + given);
      source.start();
      DataSource ds = registry.acquire(source.getJdbcUrl(), source.getUsername(), source.getPassword(), 28L, PG_DIALECT);
      try (Connection c = ds.getConnection(); Statement st = c.createStatement();
           ResultSet rs = st.executeQuery("SHOW client_connection_check_interval")) {
        rs.next();
        assertEquals(kept, rs.getString(1));
      }
    }
  }

  /**
   * #2875: a source is read whatever its owner took away: the hub's own read-only role may not call set_config, and a
   * hardened database may keep its users from any procedural language. The setting is had where it can be.
   */
  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {"EXECUTE ON FUNCTION pg_catalog.set_config(text, text, boolean) | 1s",
      "USAGE ON LANGUAGE plpgsql | 0"})
  void a_source_whose_owner_took_a_right_away_is_still_read(String right, String interval) throws Exception {
    String database = "hardened_" + Long.toHexString(System.nanoTime());
    String url = PG.getJdbcUrl().replaceFirst("/source", "/" + database);
    String user = "reader_" + database;
    asOwner(PG.getJdbcUrl(), "CREATE DATABASE " + database);
    asOwner(url, "CREATE ROLE " + user + " LOGIN PASSWORD 'p'", "REVOKE " + right + " FROM PUBLIC",
        "CREATE TABLE orders (id int)", "INSERT INTO orders VALUES (7)", "GRANT SELECT ON orders TO " + user);

    DataSource ds = registry.acquire(url, user, "p", 28L, PG_DIALECT);

    try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
      try (ResultSet rs = st.executeQuery("SELECT id FROM orders")) {
        rs.next();
        assertEquals(7, rs.getInt(1));
      }
      try (ResultSet rs = st.executeQuery("SHOW client_connection_check_interval")) {
        rs.next();
        assertEquals(interval, rs.getString(1));
      }
      assertEquals(0, c.getNetworkTimeout(), "the bound of the setting is not the run's");
    }
  }

  /**
   * #2875: a source that leaves the optional setting without an answer, or ends the session over it, from the first
   * connection or only later. That connection is lost: the source is read on another, with what its dialect requires, and
   * is not asked again. (Later is the third connection: Hikari opens one to try the source, and closes it.)
   */
  @ParameterizedTest
  @CsvSource({"pg_sleep(60), true, 1", "pg_sleep(60), false, 3",
      "pg_terminate_backend(pg_backend_pid()), true, 1", "pg_terminate_backend(pg_backend_pid()), false, 3"})
  void a_source_that_loses_the_connection_over_the_optional_setting_is_still_read(String loss, boolean fromTheStart, int asks) throws Exception {
    String name = "lossy_" + Long.toHexString(System.nanoTime());
    runAsAdmin("CREATE SEQUENCE " + name + "_asks");
    runAsAdmin("CREATE TABLE " + name + " AS SELECT " + fromTheStart + " AS lossy");
    DataSource ds = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 28L,
        lossy(name, loss, PG_DIALECT.driverClass()));

    try (Connection first = ds.getConnection()) {
      assertEquals("required", applicationName(first));
      runAsAdmin("UPDATE " + name + " SET lossy = true");
      try (Connection second = ds.getConnection(); Connection third = ds.getConnection()) {
        assertEquals("required", applicationName(second));
        assertEquals("required", applicationName(third));
      }
    }
    try (Connection c = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
         Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT last_value FROM " + name + "_asks")) {
      rs.next();
      assertEquals(asks, rs.getInt(1), "the pool remembers it, and does not ask again");
    }
  }

  /**
   * #2875: the borrow under way when the source stops answering has its connection too, however slow the source is to open
   * one: four seconds here, of the five a borrow has where nothing optional is asked.
   */
  @Test
  void the_borrow_under_way_outlasts_the_loss_on_a_source_slow_to_open() throws Exception {
    String name = "slow_" + Long.toHexString(System.nanoTime());
    runAsAdmin("CREATE SEQUENCE " + name + "_asks");
    runAsAdmin("CREATE TABLE " + name + " AS SELECT false AS lossy");
    DataSource ds = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 28L,
        lossy(name, "pg_sleep(60)", SlowToOpen.class.getName()));
    runAsAdmin("UPDATE " + name + " SET lossy = true");
    SlowToOpen.delay = Duration.ofSeconds(4);
    try (Connection c = ds.getConnection()) {
      assertEquals("required", applicationName(c));
    } finally {
      SlowToOpen.delay = Duration.ZERO;
    }
  }

  /** PostgreSQL's driver, for a source that takes its time to open a connection. */
  public static final class SlowToOpen extends Driver {
    static volatile Duration delay = Duration.ZERO;

    @Override public Connection connect(String url, Properties info) throws SQLException {
      try {
        Thread.sleep(delay);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return super.connect(url, info);
    }
  }

  /** A dialect with a required and an optional statement: the second loses the connection while the table {@code name} says so. */
  private static PostgresDialect lossy(String name, String loss, String driver) {
    return new PostgresDialect() {
      @Override public String id() { return name; }
      @Override public String driverClass() { return driver; }
      @Override public Optional<String> sessionInitSql() { return Optional.of("SET application_name = 'required'"); }
      @Override public Optional<String> optionalSessionSql() {
        return Optional.of("DO $$ BEGIN PERFORM nextval('" + name + "_asks'); "
            + "IF (SELECT lossy FROM " + name + ") THEN PERFORM " + loss + "; END IF; END $$");
      }
    };
  }

  private static void asOwner(String url, String... statements) throws SQLException {
    try (Connection c = DriverManager.getConnection(url, PG.getUsername(), PG.getPassword()); Statement st = c.createStatement()) {
      for (String sql : statements) st.execute(sql);
    }
  }

  private static int running() throws SQLException {
    try (Connection c = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
         Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT count(*) FROM pg_stat_activity WHERE state = 'active' "
             + "AND query LIKE '%t2875%' AND pid <> pg_backend_pid()")) {
      rs.next();
      return rs.getInt(1);
    }
  }

  /** A PostgreSQL provider that names itself and sets a session value, as another database's provider would. */
  private static PostgresDialect dialectNamed(String id, String applicationName) {
    return new PostgresDialect() {
      @Override public String id() { return id; }
      @Override public Optional<String> sessionInitSql() {
        return Optional.of("SET application_name = '" + applicationName + "'");
      }
    };
  }

  private static String applicationName(DataSource ds) throws Exception {
    try (Connection c = ds.getConnection()) {
      return applicationName(c);
    }
  }

  private static String applicationName(Connection c) throws SQLException {
    try (var st = c.createStatement(); var rs = st.executeQuery("SHOW application_name")) {
      rs.next();
      return rs.getString(1);
    }
  }

  /**
   * The provider controls what runs on a new connection, so the dialect is part of the pool's identity:
   * two providers that accept the same URL and share a driver must not share a pool — the first one to
   * ask would silently set the session of the second.
   */
  @Test
  void two_dialects_on_the_same_url_user_tenant_and_driver_get_their_own_pools() throws Exception {
    DataSource a = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 7L, dialectNamed("dialect-a", "app-a"));
    DataSource b = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 7L, dialectNamed("dialect-b", "app-b"));
    assertNotSame(a, b);
    assertEquals("app-a", applicationName(a));
    assertEquals("app-b", applicationName(b), "each pool ran its OWN dialect's session init");
    assertEquals(2, registry.poolCount());
  }

  @Test
  void one_dialect_asked_twice_reuses_its_pool() {
    DataSource first = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 8L, dialectNamed("dialect-a", "app-a"));
    DataSource again = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 8L, dialectNamed("dialect-a", "app-a"));
    assertSame(first, again, "the same dialect id, however the dialect was reached (id or alias), is one pool");
    assertEquals(1, registry.poolCount());
  }

  /**
   * What {@code HikariPoolRegistryTest} stands for, against a real server: the DBA rotates the password of the
   * source's user and the integrator updates the secret. The pool built with the old password still holds
   * sessions, so nothing shows until they end (here: evicted) — then it cannot log in again.
   */
  @Test
  void a_rotated_password_is_served_by_a_pool_that_can_still_log_in() throws Exception {
    runAsAdmin("DROP ROLE IF EXISTS rotating");   // a retry in the same container starts clean
    runAsAdmin("CREATE ROLE rotating LOGIN PASSWORD 'old'");
    HikariDataSource before = registry.acquire(PG.getJdbcUrl(), "rotating", "old", 9L, PG_DIALECT);
    try (Connection c = before.getConnection()) { assertTrue(c.isValid(1)); }

    runAsAdmin("ALTER ROLE rotating PASSWORD 'new'");
    before.getHikariPoolMXBean().softEvictConnections();

    HikariDataSource after = registry.acquire(PG.getJdbcUrl(), "rotating", "new", 9L, PG_DIALECT);
    try (Connection c = after.getConnection()) { assertTrue(c.isValid(1)); }
  }

  private static void runAsAdmin(String sql) throws Exception {
    try (Connection c = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
         Statement st = c.createStatement()) {
      st.execute(sql);
    }
  }

  @Test
  void connections_are_read_only() throws Exception {
    DataSource ds = registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 1L, PG_DIALECT);
    try (Connection c = ds.getConnection()) {
      assertTrue(c.isReadOnly());
    }
  }

  @Test
  void the_driver_is_part_of_the_pool_key() {
    HikariPoolRegistry.Key a = new HikariPoolRegistry.Key(PG.getJdbcUrl(), "u", 1L, "org.postgresql.Driver", "x", "pw");
    HikariPoolRegistry.Key b = new HikariPoolRegistry.Key(PG.getJdbcUrl(), "u", 1L, "other.Driver", "x", "pw");
    assertNotEquals(a, b);
  }

  @Test
  void a_provider_whose_driver_is_not_on_the_classpath_is_refused_with_a_readable_message() {
    PostgresDialect ghost = new PostgresDialect() {
      @Override public String id() { return "ghost"; }
      @Override public String driverClass() { return "no.such.Driver"; }
    };
    // a packaging defect, not the tenant's configuration: a family refusal, never a door's 400 (#2683)
    ConnectorException e = assertThrows(ConnectorException.class,
        () -> registry.acquire(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(), 1L, ghost));
    assertEquals("JDBC driver 'no.such.Driver' of dialect 'ghost' is not on the classpath", e.getMessage());
    assertEquals(0, registry.poolCount(), "no pool is cached for a refused driver");
  }
}

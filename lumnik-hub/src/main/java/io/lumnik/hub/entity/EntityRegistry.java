package io.lumnik.hub.entity;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.tenant.ManifestOwner;
import io.quarkus.agroal.DataSource;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * The stored Entities, as this node holds them. A name is unique on the hub; an Entity is read by the tenant it was
 * applied from, or by every tenant when it has no owner ({@link ManifestOwner}, #2050). So two families of reads: the
 * tenant's ({@code find(tenant, name)} and the like), for every door and every check made at an apply, and the hub's
 * own ({@code …Hubwide}), for the hub's work on rows RLS already isolates, through a binding an apply checked (a
 * SearchIndex, a Process, a Workflow): never for what a caller reads.
 */
@ApplicationScoped
public class EntityRegistry {

  private static final Logger LOG = Logger.getLogger(EntityRegistry.class);

  @Inject
  @DataSource("admin")
  Instance<AgroalDataSource> adminDsInstance;

  @Inject
  Instance<EntityManifestParser> parserInstance;

  /** An Entity, and the tenant it belongs to ({@code null}: shared). */
  private record Held(EntityManifest manifest, Long owner) {}

  /**
   * The Entities this node holds, with the fingerprint of the table they were read from: one object, so that nobody reads the
   * one of a load and the other of another (#2876).
   *
   * @param fingerprint {@code null} when they are no longer the table as it was read: never read, or an apply made here since
   * @param whole       false when a row could not be read, the definition this node had kept in its place
   */
  private record Copy(Map<String, Held> byName, String fingerprint, boolean whole) {

    /** This copy with one Entity put, or gone when {@code held} is null. */
    Copy with(String key, Held held) {
      Map<String, Held> changed = new HashMap<>(byName);
      if (held == null) changed.remove(key);
      else changed.put(key, held);
      return new Copy(changed, null, false);
    }
  }

  /** Replaced whole, under {@link #swapLock}, never changed in place: a reader sees one table or the other, never an empty one. */
  private volatile Copy copy = new Copy(Map.of(), null, false);

  /**
   * Held by a load from its read of the table to its swap: the loads follow one another, so one that read earlier never
   * replaces what a later one published.
   */
  private final ReentrantLock loading = new ReentrantLock();

  /**
   * Applies and deletes this node made, counted under {@link #swapLock}: a refresh that read before one and swapped
   * after it must not take it back.
   */
  private long localWrites;

  /**
   * Held for the in-memory swaps only (never a database read or a parse): a load's check of {@link #localWrites} and its swap,
   * {@link #put} and {@link #remove}. A write landing between the check and the swap would otherwise be taken back.
   */
  final Object swapLock = new Object();

  /** Test seam: runs after the refresh's generation check, inside the lock, before the swap. */
  Runnable afterCheck = () -> {};

  @PostConstruct
  void load() {
    if (adminDsInstance.isUnsatisfied()) return;
    loadFromDb();
  }

  /** One stored Entity as the table holds it: the key, the YAML not yet read, and its owner. */
  record Row(String name, String yaml, Long owner) {}

  /** The stored rows, unparsed, and their fingerprint ({@link #fingerprint}). */
  record Table(List<Row> rows, String fingerprint) {}

  /**
   * The table, its rows and its fingerprint by one statement: of one moment. A failure to reach it is the server's and
   * propagates; it is never "no such Entity".
   */
  Table readTable() {
    record Read(Row row, String fingerprint) {}
    List<Read> read = Jdbc.query(adminDsInstance.get(), "EntityRegistry.readTable",
        "SELECT name, yaml_text, owner_tenant_id, (" + FINGERPRINT + ") FROM connector.entity_manifest", ps -> {},
        rs -> new Read(new Row(rs.getString(1), rs.getString(2), rs.getObject(3, Long.class)), rs.getString(4)));
    return new Table(read.stream().map(Read::row).toList(), read.isEmpty() ? "" : read.getFirst().fingerprint());
  }

  /** The row as an Entity; a row whose name is not its YAML's name is a data-integrity violation. */
  private EntityManifest parse(Row row) {
    EntityManifest m = parserInstance.get().parse(row.yaml());
    if (!m.name().toLowerCase(Locale.ROOT).equals(row.name()))
      throw new IllegalStateException("entity_manifest row '" + row.name()
          + "' has yaml name '" + m.name() + "' — names diverged, manual intervention required");
    return m;
  }

  /** Reads every stored Entity at the start, where one that cannot be read is a failure. Package-private for testing. */
  void loadFromDb() {
    load(true);
  }

  /**
   * How the stored Entities look right now, in one statement: a digest of every row's name, YAML and scopes. Of the
   * content, not of a timestamp: {@code updated_at} is the time a transaction BEGAN, so a re-apply that commits after a
   * later-started one would leave a count and a latest write that did not move.
   */
  String fingerprint() {
    return Jdbc.queryOne(adminDsInstance.get(), "EntityRegistry.fingerprint", FINGERPRINT, ps -> {}, rs -> rs.getString(1)).orElse("");
  }

  /** {@link #fingerprint()} on a connection the caller holds: what {@link #follows} is asked of. */
  public static String fingerprint(Connection c) {
    return Jdbc.queryOne(c, "EntityRegistry.fingerprint", FINGERPRINT, ps -> {}, rs -> rs.getString(1)).orElse("");
  }

  private static final String FINGERPRINT = "SELECT COALESCE(md5(string_agg(name || ':' || md5(yaml_text) || ':' || scopes::text "
      + "|| ':' || COALESCE(owner_tenant_id::text, ''), '|' ORDER BY name)), '') FROM connector.entity_manifest";

  /**
   * Whether this node's copy was read from the table as {@code stored} says it is, a row it cannot read kept as it was. For
   * who must not decide on a definition another node has replaced (#2876): it calls {@link #refreshIfChanged} when not.
   */
  public boolean follows(String stored) {
    return stored.equals(copy.fingerprint());
  }

  /**
   * Follows the table (#1836). {@code entity_manifest} is global but each node keeps a copy, loaded at start and on a
   * miss: an Entity applied or deleted on another node was never seen here. The gate that stages a source's events and
   * the consumers that read them decide from this copy, so a source added elsewhere was not staged and its change was
   * missed for good. Each tick asks the table for its fingerprint and reads the rows only when it moved.
   *
   * <p>A node is at most one tick behind, not zero. Whoever stages an event or evaluates one asks first ({@link #follows},
   * #2876); any other reader decides on the previous definition in that window. A definition this node cannot read keeps the last one it could, and the next tick tries again
   * (said once per change): a failure that was not the definition's own heals by itself.
   */
  public void refreshIfChanged() {
    String stored = fingerprint();
    if (isWholeAt(stored)) return;
    loading.lock();
    try {
      if (!isWholeAt(stored)) load(false);   // another load may just have read it
    } finally {
      loading.unlock();
    }
  }

  private boolean isWholeAt(String stored) {
    Copy held = copy;
    return held.whole() && stored.equals(held.fingerprint());
  }

  /**
   * Reads the table and publishes it, its content and its fingerprint together, one load at a time. A row that cannot be read
   * keeps the definition this node has, said once per change of the table, or fails the load when {@code strict}.
   *
   * @return false when an apply or a delete landed on THIS node while the rows were read: they may be older than what it did,
   *     and swapping them in would take it back. Nothing is published; the caller or the next tick reads again
   */
  private boolean load(boolean strict) {
    loading.lock();
    try {
      long writes;
      synchronized (swapLock) {
        writes = localWrites;
      }
      Table table = readTable();
      Copy before = copy;
      Map<String, Held> read = new HashMap<>();
      boolean whole = true;
      for (Row row : table.rows()) {
        String key = row.name().toLowerCase(Locale.ROOT);
        try {
          read.put(key, new Held(parse(row), row.owner()));
        } catch (RuntimeException unreadable) {
          if (strict) throw unreadable;
          whole = false;
          if (!table.fingerprint().equals(before.fingerprint())) {
            LOG.errorf("EntityRegistry: the stored Entity '%s' cannot be read (%s) — keeping the definition this node has",
                row.name(), describe(unreadable));
          }
          LOG.debug("EntityRegistry load failure", unreadable);
          Held kept = before.byName().get(key);
          if (kept != null) read.put(key, kept);
        }
      }
      synchronized (swapLock) {
        if (writes != localWrites) return false;
        afterCheck.run();
        copy = new Copy(read, table.fingerprint(), whole);
      }
      return true;
    } finally {
      loading.unlock();
    }
  }

  @Scheduled(every = "${lumnik.entity.registry.refresh-every:3s}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void tick() {
    if (adminDsInstance.isUnsatisfied()) return;
    try {
      refreshIfChanged();
    } catch (RuntimeException e) {
      LOG.errorf("EntityRegistry: the stored Entities cannot be re-read (%s) — keeping this node's copy", describe(e));
      LOG.debug("EntityRegistry refresh failure", e);
    }
  }

  /** An Entity this node just applied, and its owner ({@link ManifestOwner#of}). */
  public void put(EntityManifest m, Long owner) {
    synchronized (swapLock) {
      localWrites++;
      copy = copy.with(m.name().toLowerCase(Locale.ROOT), new Held(m, owner));
    }
  }

  /** The Entity of this name when this tenant reads it, else null. */
  public EntityManifest find(long tenant, String name) {
    Held h = held(name);
    return h != null && ManifestOwner.reads(tenant, h.owner()) ? h.manifest() : null;
  }

  /** The Entity of this name, whoever owns it: the hub's own work only (see the class). */
  public EntityManifest findHubwide(String name) {
    Held h = held(name);
    return h == null ? null : h.manifest();
  }

  private Held held(String name) {
    return name == null ? null : copy.byName().get(name.toLowerCase(Locale.ROOT));
  }

  /**
   * {@link #findReloadingIfMissingHubwide}, for this tenant: what it does not read is missing. A name this node holds
   * for another owner is reloaded for too: another node may have seen it deleted and re-applied by this tenant.
   */
  public EntityManifest findReloadingIfMissing(long tenant, String name) {
    EntityManifest m = find(tenant, name);
    if (m != null) return m;
    if (held(name) == null) reload();
    else reloadOne(name);   // held for another owner: that row alone, not every manifest
    return find(tenant, name);
  }

  /** The stored row of this name, unparsed. A failure to reach the table is the server's and propagates. */
  Optional<Row> readRow(String key) {
    return Jdbc.queryOne(adminDsInstance.get(), "EntityRegistry.readRow",
        "SELECT name, yaml_text, owner_tenant_id FROM connector.entity_manifest WHERE name = ?",
        ps -> ps.setString(1, key), rs -> new Row(rs.getString(1), rs.getString(2), rs.getObject(3, Long.class)));
  }

  /** The unreadable rows {@link #reloadOne} already said, by their text: said once each, not at every request. */
  private final Map<String, String> unreadableRows = new ConcurrentHashMap<>();

  /**
   * Re-reads the one stored Entity of this name: as stored now, or gone. A load like the others, one at a time; put in unless
   * this node applied or deleted one meanwhile. One that changed leaves this copy at no known state of the table, so the
   * next who asks reads it whole. A row it cannot read keeps what it has, said once.
   */
  private void reloadOne(String name) {
    String key = name.toLowerCase(Locale.ROOT);
    loading.lock();
    try {
      long writes;
      synchronized (swapLock) {
        writes = localWrites;
      }
      Optional<Row> row = readRow(key);
      Held now = null;
      if (row.isPresent()) {
        try {
          now = new Held(parse(row.get()), row.get().owner());
        } catch (RuntimeException unreadable) {
          if (!row.get().yaml().equals(unreadableRows.put(key, row.get().yaml()))) {
            LOG.errorf("EntityRegistry: the stored Entity '%s' cannot be read (%s)", key, describe(unreadable));
          }
          LOG.debug("EntityRegistry single read failure", unreadable);
          return;
        }
      }
      synchronized (swapLock) {
        if (writes == localWrites && !Objects.equals(now, copy.byName().get(key))) copy = copy.with(key, now);
      }
    } finally {
      loading.unlock();
    }
  }

  /**
   * {@link #findHubwide} that re-reads the manifests from the DB once on a cache miss, then retries:
   * a second hub instance's cold/stale map must not be trusted to say an entity does not exist.
   */
  public EntityManifest findReloadingIfMissingHubwide(String name) {
    EntityManifest m = findHubwide(name);
    if (m == null) {
      reload();
      m = findHubwide(name);
    }
    return m;
  }

  /**
   * Re-reads every stored Entity for a name this node does not hold. A failure to reach the table propagates: it is not a
   * miss. Read again when an apply made here overtook it, or the name would be missed for that.
   */
  private void reload() {
    for (int i = 0; i < 3 && !load(false); i++) LOG.debug("EntityRegistry: an apply made here overtook a load, read again");
  }

  /** The registry's own words for an invariant it broke (they name the row, never the YAML); only the kind for a parser's, which quote the text. */
  private static String describe(RuntimeException e) {
    return e instanceof IllegalStateException ? e.getMessage() : e.getClass().getSimpleName();
  }

  /** One entity as stored right now: its exact YAML (a version other writes can bind to), scopes and owner. */
  public record Stored(String yaml, List<String> scopes, Long owner) {}

  /**
   * The row itself, read from the table rather than from the map (a cache hit may be behind), for a door that must decide on
   * the stored definition rather than on this instance's copy (#669: a SearchIndex apply validates
   * columns and scopes against it, then binds its write to {@code yaml}).
   */
  public Optional<Stored> stored(long tenant, String name) {
    return storedHubwide(name).filter(s -> ManifestOwner.reads(tenant, s.owner()));
  }

  /** {@link #stored(long, String)}, whoever owns it: the hub's own work only (see the class). */
  public Optional<Stored> storedHubwide(String name) {
    if (name == null) return Optional.empty();
    return Jdbc.queryOne(adminDsInstance.get(), "EntityRegistry.storedHubwide", STORED, ps -> ps.setString(1, name.toLowerCase(Locale.ROOT)),
        EntityRegistry::stored);
  }

  /** {@link #storedHubwide(String)} on a connection the caller holds: one that waits for a second starves its pool (#2855). */
  public static Optional<Stored> storedHubwide(Connection c, String name) {
    if (name == null) return Optional.empty();
    return Jdbc.queryOne(c, "EntityRegistry.storedHubwide", STORED, ps -> ps.setString(1, name.toLowerCase(Locale.ROOT)),
        EntityRegistry::stored);
  }

  private static final String STORED = "SELECT yaml_text, scopes, owner_tenant_id FROM connector.entity_manifest WHERE name = ?";

  private static Stored stored(ResultSet rs) throws SQLException {
    return new Stored(rs.getString(1), scopes(rs.getArray(2)), rs.getObject(3, Long.class));
  }

  /**
   * A {@code text[]} of scope tags as a list. Arrays.asList, not List.of: a NULL element in the text[]
   * would make List.of throw, and a malformed row must be REFUSED (allowsAll sees a tag nobody holds),
   * not answered 500.
   */
  public static List<String> scopes(Array arr) throws SQLException {
    return arr == null ? List.of() : Arrays.asList((String[]) arr.getArray());
  }

  /** Drop a manifest from the in-memory map (its row is removed from the DB by the compiler). */
  public void remove(String name) {
    synchronized (swapLock) {
      localWrites++;
      if (name != null) copy = copy.with(name.toLowerCase(Locale.ROOT), null);
    }
  }

  /** Every manifest this tenant reads, sorted by name — deterministic iteration for the aggregate reads. */
  public List<EntityManifest> all(long tenant) {
    return sorted(copy.byName().values().stream().filter(h -> ManifestOwner.reads(tenant, h.owner())).map(Held::manifest));
  }

  /**
   * The columns of {@code table} (without its schema) this tenant's Entities read (#2721). A shared Entity is not the
   * tenant's to change, and its table may be another tenant's file under the same name: of one, only the columns this
   * tenant's own data has brought.
   */
  public Set<String> columnsReadFrom(long tenant, String table) {
    Set<String> columns = new LinkedHashSet<>();
    Set<String> shared = new LinkedHashSet<>();
    for (Held h : copy.byName().values()) {
      if (ManifestOwner.reads(tenant, h.owner())) (h.owner() == null ? shared : columns).addAll(h.manifest().columnsReadFrom(table));
    }
    if (!shared.isEmpty()) {
      shared.retainAll(Jdbc.transaction(adminDsInstance.get(), "EntityRegistry.columnsReadFrom",
          (Jdbc.TxFunction<Set<String>>) c -> DynamicTableRegistry.columns(c, tenant, EntityViewCompiler.SCHEMA, table).mine()));
      columns.addAll(shared);
    }
    return columns;
  }

  /** Every manifest, whoever owns it: the hub's own work only (see the class). */
  public List<EntityManifest> allHubwide() {
    return sorted(copy.byName().values().stream().map(Held::manifest));
  }

  private static List<EntityManifest> sorted(Stream<EntityManifest> manifests) {
    return manifests.sorted(Comparator.comparing(EntityManifest::name, String.CASE_INSENSITIVE_ORDER)).toList();
  }
}

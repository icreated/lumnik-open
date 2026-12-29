package io.lumnik.hub.entity;

import io.lumnik.hub.entity.EntityViewCompiler.Sources;
import io.lumnik.hub.sql.SqlIdentifiers;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.sql.SqlIdentifiers.quoteLiteral;

/**
 * #2720: the rows and the values an Entity's view leaves out, as relations a metric over it counts within its own
 * filters. Two relations, each with {@link #LOST}, the columns whose value is missing on that row — a filter on one of
 * them cannot put the row outside the figure:
 * <ul>
 *   <li>{@link #keyless}: each source row without its whole match key (its identity, under {@code resolution:}), with its
 *       table and whether its source accepts it. The whole table is read, never the newest run's rows only: without a
 *       key, nothing says one row replaced another;</li>
 *   <li>{@link #unread}: each row of the view holding a value in a unit that converts into none.</li>
 * </ul>
 * An Entity over another's view carries what that one left out: its rows without a key as rows of its own, its unread
 * values by the row they reach. A lookup that meets nothing is no loss; one that meets an unread value is. Each relation
 * reads the lookups and the Entities beneath that its caller's columns need, no other.
 */
public final class EntityLeftOutSql {

  /** The canonical columns whose value is missing on the row: a {@code text[]}. */
  public static final String LOST = "_lumnik_lost";
  /** The source table of a row without its key, {@code schema.name}. */
  public static final String TABLE = "_lumnik_table";
  /** Whether that source accepts it. */
  public static final String ACCEPTED = "_lumnik_accepted";

  /** {@code blankIsNoKey}: the rule of its view, which may be an earlier hub's still ({@link EntityViewCompiler#blankIsNoKey}). */
  private record Stored(EntityManifest m, Sources sources, boolean blankIsNoKey) {}

  private final Connection c;
  private final long tenant;
  private final String entity;
  private final Map<String, Optional<Stored>> stored = new HashMap<>();
  /** The Entities on the way down: one met again (a cycle no apply lets through) is not followed. */
  private final Set<String> path = new HashSet<>();

  /** Of {@code entity}, the stored manifests read as {@code tenant} reads them, on {@code c}, in its snapshot. */
  public EntityLeftOutSql(Connection c, long tenant, String entity) {
    this.c = c;
    this.tenant = tenant;
    this.entity = entity.toLowerCase(Locale.ROOT);
  }

  /**
   * The source rows, those of the Entities beneath included, that reach no row of the view for want of a key. It has the
   * fused columns, the previous readings (unknown) and, of the lookups, those that give one of {@code tested}, the
   * columns the caller names in its SQL.
   */
  public String keyless(Collection<String> tested) {
    return keyless(entity, tested);
  }

  /** The view's rows with an unread value in one of {@code read} or of what they come from; empty when none can have one. */
  public Optional<String> unread(Collection<String> read) {
    return unread(entity, read);
  }

  /** Whether a row of either relation misses the value of one of {@code read}, or of a column it comes from. */
  public String anyLost(Collection<String> read) {
    return anyLost(quoteIdent(LOST), of(entity).m(), read);
  }

  /** {@code read} and every column of the row they come from. */
  public Set<String> dependencies(Collection<String> read) {
    return of(entity).m().dependencies(read);
  }

  private Optional<Stored> stored(String name) {
    return stored.computeIfAbsent(name, n -> MetricJoiners.readableEntity(c, tenant, n)
        .map(m -> new Stored(m, EntityViewCompiler.sources(c, m).withVocabulary(EntityViewCompiler.ownerUnits(c, m.name())),
            EntityViewCompiler.blankIsNoKey(c, m.name()))));
  }

  private Stored of(String name) {
    return stored(name).orElseThrow(() -> new IllegalStateException("the tenant reads no entity " + name));
  }

  /** The Entity whose view {@code table} is, not on the way down already; empty for a table a connector writes. */
  private Optional<String> beneath(String table) {
    return Optional.ofNullable(EntityViewCompiler.entityNameFromView(EntityViewCompiler.SCHEMA + "." + table))
        .map(name -> name.toLowerCase(Locale.ROOT)).filter(name -> !path.contains(name) && stored(name).isPresent());
  }

  // ---- rows without their key

  private String keyless(String name, Collection<String> tested) {
    Stored e = of(name);
    EntityManifest m = e.m();
    path.add(name);
    try {
      List<String> branches = new ArrayList<>();
      for (EntityManifest.Source s : m.sources()) {
        Optional<String> inner = beneath(s.table());
        if (inner.filter(i -> alwaysKeyed(e, s, of(i))).isEmpty()) branches.add(own(e, s, inner, tested));
        inner.ifPresent(i -> branches.add(from(e, s, i, tested)));
      }
      String rows = String.join("\nUNION ALL\n", branches);
      List<EntityManifest.Join> joins = lookups(m, tested);
      if (!joins.isEmpty())
        rows = EntityViewCompiler.joinedBody(m, joins, rows, e.sources(), List.of(LOST, TABLE, ACCEPTED));
      // no key, so no reading before the latest: the columns are the view's, each unknown
      List<String> columns = new ArrayList<>();
      m.fusedColumns().forEach(column -> columns.add("f." + quoteIdent(column)));
      for (String before : m.previousColumns())
        columns.add(none(EntityViewCompiler.rowColumnType(m, e.sources(), before)) + " AS " + quoteIdent(before));
      columns.add("f." + quoteIdent(TABLE));
      columns.add("f." + quoteIdent(ACCEPTED));
      StringBuilder from = new StringBuilder(" FROM (").append(rows).append(") f");
      String lost = "f." + quoteIdent(LOST);
      int k = 0;
      for (EntityManifest.Join j : joins) {
        j.map().values().forEach(column -> columns.add("f." + quoteIdent(column)));
        Optional<Unread> unread = unreadBeneath(j.table(), j.map(), Set.copyOf(tested));   // looked up, and unread there
        if (unread.isEmpty()) continue;
        String alias = "l" + k++;
        from.append(byLookup(e, j, unread.get(), alias));
        lost += " || coalesce(" + alias + ".lost, '{}')";
      }
      return "SELECT " + String.join(", ", columns) + ", " + lost + " AS " + quoteIdent(LOST) + from;
    } finally {
      path.remove(name);
    }
  }

  /** The lookups that give one of {@code tested}: each is read whole, so none for nothing. */
  private static List<EntityManifest.Join> lookups(EntityManifest m, Collection<String> tested) {
    return m.joins().stream().filter(j -> j.map().values().stream().anyMatch(tested::contains)).toList();
  }

  /** The canonical columns that key a row of {@code s}: the match, or its identity under {@code resolution:}. */
  private static List<String> keys(EntityManifest m, EntityManifest.Source s) {
    return m.resolution() == null ? m.match() : List.of(s.map().get(m.resolution().physicalIdentityColumn(s)));
  }

  /**
   * Whether each row of {@code inner}'s view has {@code s}'s whole key: read off columns that view groups by, under a rule
   * no looser than {@code e}'s.
   */
  private static boolean alwaysKeyed(Stored e, EntityManifest.Source s, Stored inner) {
    Map<String, String> physical = EntityViewCompiler.validatedCanonToSrc(e.m(), s);
    return inner.m().resolution() == null && (inner.blankIsNoKey() || !e.blankIsNoKey())
        && keys(e.m(), s).stream().allMatch(k -> inner.m().match().contains(physical.get(k)));
  }

  /** The rows of source {@code s}'s own table without their key. */
  private String own(Stored e, EntityManifest.Source s, Optional<String> inner, Collection<String> tested) {
    EntityManifest m = e.m();
    Map<String, String> physical = EntityViewCompiler.validatedCanonToSrc(m, s);
    List<String> keys = keys(m, s);
    List<String> lost = unknown(m, s);
    for (String key : keys) lost.add(when(EntityViewCompiler.missingKey(s, e.sources(), physical.get(key), e.blankIsNoKey()), key));
    lost.addAll(unconverted(e, s));
    // a row of another Entity's view may miss a value there already
    List<String> readBeneath = readOf(m, s, tested);
    Optional<String> marked = inner.flatMap(i -> marked(i, readBeneath));
    if (marked.isPresent())
      s.map().forEach((phys, canonical) -> lost.add(when(anyLost(quoteIdent(LOST), of(inner.get()).m(), List.of(phys)), canonical)));
    String without = keys.stream().map(k -> EntityViewCompiler.missingKey(s, e.sources(), physical.get(k), e.blankIsNoKey())).collect(Collectors.joining(" OR "));
    return branch(e, s, array(lost), quoteLiteral(s.fqn()) + "::text", String.valueOf(s.acceptsRowsWithoutKey()))
        + " FROM " + marked.map(rows -> "(" + rows + ") x").orElse(EntityViewCompiler.SCHEMA + "." + quoteIdent(s.table()))
        + " WHERE " + without;
  }

  /** The physical columns of {@code s} that {@code tested} come from, each with the column its unit is read from. */
  private static List<String> readOf(EntityManifest m, EntityManifest.Source s, Collection<String> tested) {
    Set<String> needed = new HashSet<>(m.dependencies(tested));
    for (String column : List.copyOf(needed)) {
      String unit = SourceUnits.perRowColumn(s, column);
      if (unit != null) needed.add(unit);
    }
    return s.map().entrySet().stream().filter(x -> needed.contains(x.getValue())).map(Map.Entry::getKey).toList();
  }

  /** The columns of a row of {@code s} whose own unit converts into none. */
  private static List<String> unconverted(Stored e, EntityManifest.Source s) {
    return s.units().keySet().stream().map(column -> when(SourceUnits.unconvertible(e.sources().vocabulary(), e.m(), s,
        column, "") + " IS NOT NULL", column)).toList();
  }

  /** The rows the Entity {@code inner}, whose view source {@code s} reads, left out for want of its own key. */
  private String from(Stored e, EntityManifest.Source s, String inner, Collection<String> tested) {
    EntityManifest f = of(inner).m();
    List<String> testedBeneath = readOf(e.m(), s, tested);
    Set<String> held = new HashSet<>(f.fusedColumns());
    held.addAll(f.previousColumns());
    lookups(f, testedBeneath).forEach(j -> held.addAll(j.map().values()));
    // every column the source maps: one the inner view computes is unknown, and one no filter reads is not looked up
    List<String> columns = new ArrayList<>(List.of("i." + quoteIdent(LOST), "i." + quoteIdent(TABLE), "i." + quoteIdent(ACCEPTED)));
    List<String> lost = unknown(e.m(), s);
    s.map().forEach((phys, canonical) -> {
      boolean known = held.contains(phys);
      columns.add((known ? "i." + quoteIdent(phys) : none(e.sources().typeOf(s.table(), phys))) + " AS " + quoteIdent(phys));
      lost.add(known ? when(anyLost(quoteIdent(LOST), f, List.of(phys)), canonical) : quoteLiteral(canonical));
    });
    lost.addAll(unconverted(e, s));
    return branch(e, s, array(lost), quoteIdent(TABLE), quoteIdent(ACCEPTED))
        + " FROM (SELECT " + String.join(", ", columns) + " FROM (" + keyless(inner, testedBeneath) + ") i) x";
  }

  /** What no row of {@code s} without a key can say: the other sources' columns, and any reading before the latest. */
  private static List<String> unknown(EntityManifest m, EntityManifest.Source s) {
    List<String> columns = new ArrayList<>(m.previousColumns());
    m.fusedColumns().stream().filter(column -> !s.map().containsValue(column)).forEach(columns::add);
    return columns.stream().map(SqlIdentifiers::quoteLiteral).collect(Collectors.toCollection(ArrayList::new));
  }

  /** One source row as the view's fusion would hand it to its lookups, then what is said of it. */
  private static String branch(Stored e, EntityManifest.Source s, String lost, String table, String accepted) {
    EntityManifest m = e.m();
    List<String> select = new ArrayList<>();
    Map<String, String> physical = EntityViewCompiler.validatedCanonToSrc(m, s);
    for (String column : m.fusedColumns())
      select.add(EntityViewCompiler.projected(m, s, physical, column, "", e.sources()) + " AS " + quoteIdent(column));
    for (String key : EntityViewCompiler.keyColumns(m)) select.add("NULL::text AS " + quoteIdent(key));
    select.add("'{}'::jsonb AS " + quoteIdent(EntityViewCompiler.CONFLICTS));
    if (!SourceUnits.perRow(m).isEmpty()) select.add("'{}'::jsonb AS " + quoteIdent(SourceUnits.UNITS));
    select.add(lost + " AS " + quoteIdent(LOST));
    select.add(table + " AS " + quoteIdent(TABLE));
    select.add(accepted + " AS " + quoteIdent(ACCEPTED));
    return "SELECT " + String.join(", ", select);
  }

  // ---- values in a unit nobody knows

  /** What the Entity beneath a source or a lookup did not read: its rows, and the columns they miss under our names. */
  private record Unread(String rows, Set<String> columns, List<String> lost) {

    /** Adds, per column, that {@code alias}, these rows by key, names it. */
    void said(String alias, Map<String, List<String>> unread) {
      for (String column : columns)
        unread.computeIfAbsent(column, x -> new ArrayList<>()).add(quoteLiteral(column) + " = ANY(" + alias + ".lost)");
    }
  }

  private Optional<Unread> unreadBeneath(String table, Map<String, String> map, Set<String> needed) {
    Map<String, String> mapped = new HashMap<>(map);
    mapped.values().retainAll(needed);
    if (mapped.isEmpty()) return Optional.empty();   // before the Entity beneath is read
    return beneath(table).flatMap(inner -> {
      EntityManifest f = of(inner).m();
      List<String> lost = mapped.entrySet().stream()
          .map(x -> when(anyLost("u." + quoteIdent(LOST), f, List.of(x.getKey())), x.getValue())).toList();
      return unread(inner, mapped.keySet()).map(rows -> new Unread(rows, Set.copyOf(mapped.values()), lost));
    });
  }

  private Optional<String> unread(String name, Collection<String> read) {
    return marked(name, read).map(rows -> "SELECT * FROM (" + rows + ") r WHERE cardinality(" + quoteIdent(LOST) + ") > 0");
  }

  /** Every row of the view, {@link #LOST} beside it; empty when no row can miss one of {@code read}. */
  private Optional<String> marked(String name, Collection<String> read) {
    Stored e = of(name);
    EntityManifest m = e.m();
    Set<String> needed = m.dependencies(read);
    path.add(name);
    try {
      // what says a column is unread, per column: said only where the view has no value for it. Another source's value,
      // when there is one, is the figure's, and nothing is missing from it
      Map<String, List<String>> unread = new TreeMap<>();
      StringBuilder from = new StringBuilder(" FROM ").append(EntityViewCompiler.viewName(m.name())).append(" f");
      for (String column : SourceUnits.perRow(m))
        if (needed.contains(column))
          unread.computeIfAbsent(column, x -> new ArrayList<>())
              // the operator's name, ?, is a parameter to the driver
              .add("jsonb_exists(f." + quoteIdent(SourceUnits.UNITS) + ", " + quoteLiteral(column) + ")");
      int k = 0;
      for (EntityManifest.Source s : m.sources()) {
        Map<String, String> before = new TreeMap<>(s.previousColumns(m.match()));
        before.entrySet().removeIf(x -> !needed.contains(x.getValue()) || SourceUnits.perRowColumn(s, x.getKey()) == null);
        if (!before.isEmpty()) {
          String alias = "l" + k++;
          from.append(EntityPreviousSql.unread(m, e.sources(), s, before, alias));
          before.values().forEach(x -> unread.computeIfAbsent(x, y -> new ArrayList<>()).add(alias + "." + quoteIdent(x)));
        }
        Optional<Unread> u = unreadBeneath(s.table(), s.map(), needed);
        if (u.isEmpty()) continue;
        String alias = "l" + k++;
        from.append(m.resolution() == null ? bySourceKey(e, s, u.get(), alias) : byIdentity(m, s, u.get(), alias));
        u.get().said(alias, unread);
      }
      for (EntityManifest.Join j : m.joins()) {
        Optional<Unread> u = unreadBeneath(j.table(), j.map(), needed);
        if (u.isEmpty()) continue;
        String alias = "l" + k++;
        from.append(byLookup(e, j, u.get(), alias));
        u.get().said(alias, unread);
      }
      if (unread.isEmpty()) return Optional.empty();
      List<String> lost = unread.entrySet().stream().map(x -> when("f." + quoteIdent(x.getKey()) + " IS NULL AND ("
          + String.join(" OR ", x.getValue()) + ")", x.getKey())).toList();
      return Optional.of("SELECT f.*, " + array(lost) + " AS " + quoteIdent(LOST) + from);
    } finally {
      path.remove(name);
    }
  }

  /** What the lookup {@code j} of row {@code f} meets, unread. */
  private static String byLookup(Stored e, EntityManifest.Join j, Unread u, String alias) {
    return lostBy(u, List.of(EntityViewCompiler.lookupToKey(e.m(), e.sources(), j)), "", alias)
        + EntityViewCompiler.lookupFrom(e.m(), e.sources(), j, "f") + " = " + alias + ".k0";
  }

  /** The view's row that source {@code s}'s row takes part in: the one of its match key, as the view groups it. */
  private static String bySourceKey(Stored e, EntityManifest.Source s, Unread u, String alias) {
    List<String> keys = EntityViewCompiler.groupedKey(e.m(), e.sources(), s);
    return lostBy(u, keys, "", alias) + IntStream.range(0, keys.size())
        .mapToObj(i -> "f." + quoteIdent(e.m().match().get(i)) + " = " + alias + ".k" + i).collect(Collectors.joining(" AND "));
  }

  /** The same under {@code resolution:}: the row's canonical id, or its own address while nothing resolved it. */
  private static String byIdentity(EntityManifest m, EntityManifest.Source s, Unread u, String alias) {
    String identity = "u." + quoteIdent(m.resolution().physicalIdentityColumn(s));
    return lostBy(u, List.of(EntityViewCompiler.resolvedGroup(s, identity)), EntityViewCompiler.identityJoin(m, s, identity), alias)
        + "coalesce(f._entity_id::text, f._handle) = " + alias + ".k0";
  }

  /** What {@code u}'s rows miss, once per key; the join's condition is the caller's. */
  private static String lostBy(Unread u, List<String> keys, String join, String alias) {
    String grouped = IntStream.range(0, keys.size()).mapToObj(i -> keys.get(i) + " AS k" + i).collect(Collectors.joining(", "));
    String by = IntStream.rangeClosed(1, keys.size()).mapToObj(String::valueOf).collect(Collectors.joining(", "));
    return "\nLEFT JOIN (SELECT " + grouped + ", array_agg(DISTINCT x._lumnik_column) AS lost FROM (" + u.rows() + ") u"
        + join + " CROSS JOIN LATERAL unnest(" + array(u.lost()) + ") x(_lumnik_column) GROUP BY " + by + ") " + alias
        + " ON ";
  }

  // ---- small SQL

  private static String anyLost(String lost, EntityManifest m, Collection<String> read) {
    return lost + " && ARRAY[" + m.dependencies(read).stream().map(SqlIdentifiers::quoteLiteral)
        .collect(Collectors.joining(", ")) + "]::text[]";
  }

  private static String when(String condition, String column) {
    return "CASE WHEN " + condition + " THEN " + quoteLiteral(column) + " END";
  }

  private static String array(List<String> columns) {
    return "array_remove(ARRAY[" + String.join(", ", columns) + "]::text[], NULL)";
  }

  private static String none(String type) {
    return "NULL::" + (type == null ? "text" : type);
  }
}

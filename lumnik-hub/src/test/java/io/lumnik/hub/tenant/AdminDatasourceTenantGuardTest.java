package io.lumnik.hub.tenant;

import io.lumnik.testkit.sources.SourceTree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * On the {@code admin} datasource, nothing scopes a read but the SQL itself.
 *
 * <p>{@code lumnik_admin} is BYPASSRLS. That is what lets it migrate, create the dynamic tables and
 * read across tenants where a superadmin must — and it means every statement it runs has exactly
 * one line of tenant isolation: the {@code tenant_id} predicate the developer wrote, or did not.
 * No policy, no session filter, no interceptor stands behind it. An audit calls this a gap in
 * complete mediation and looks at it first: the {@code Jdbc} calls and the raw
 * {@code adminDs.getConnection()} sites, all correct today, held by discipline alone.
 *
 * <p>This test is the discipline made mechanical. It reads PRODUCTION SOURCE: every file that
 * injects {@code @DataSource("admin")} (or {@code "tenancy"}, the same role, #1991), and every
 * SQL string in it. Adjacent string literals
 * joined by {@code +} are recombined into one statement first — a statement built by
 * concatenation must be judged whole, or a fragment like
 * {@code "SELECT card FROM connector.schema_card "} reads as unscoped when its next line is
 * {@code "WHERE tenant_id = ?"}. A statement that names a tenanted table must also name
 * {@code tenant_id}.
 *
 * <p><b>What it does NOT see:</b> SQL built at run time, and the dynamic connector tables
 * ({@code connector.t_*}). Those tables get RLS from Java at creation ({@code RlsDdl}), never from
 * a migration, so they are absent from the tenanted set below; and a statement like
 * {@code "SELECT * FROM " + fqn + " WHERE ..."} names its table in a variable this text scan
 * cannot resolve. The rule for that population belongs in the builder that emits the SQL, not
 * here — {@code DataTablesResource} carries the {@code tenant_id} predicate itself, for exactly the
 * reason this test would otherwise have to guess. This guard covers the STATIC-SQL population; it
 * says so rather than letting a reader assume the dynamic tables are covered too.
 *
 * <p>Which tables are tenanted is read from the migrations — every {@code ENABLE ROW LEVEL
 * SECURITY} across the hub, identity and rag histories — not from a list kept here. A list kept
 * here is what let V21 claim "every policy" while missing two schemas. The open edition ships
 * without rag and this guard runs there too, so a closed module may be absent from the tree
 * ({@link #CLOSED_MODULES}); an absent open module still fails.
 *
 * <p>Deliberately cross-tenant statements are named in {@link #DELIBERATE} with their reason. Each
 * is a system reader with no tenant on its thread — the four background sweeps — or a documented
 * cross-tenant admin surface. The list fails if it names a statement that no longer exists, so a
 * reason cannot outlive the code it excused.
 */
class AdminDatasourceTenantGuardTest {

  /**
   * {@code File:verb:tables} → why THAT statement may name a tenanted table without a
   * {@code tenant_id = ?} predicate. The verb is in the key so a SELECT and an UPDATE on the same
   * table are separate excuses — one reason cannot silently cover the other. Stable across edits
   * that move the SQL within the file.
   */
  private static final Map<String, String> DELIBERATE = Map.ofEntries(
      // Four background @Scheduled sweeps: no HTTP caller, no tenant on the thread, cross-tenant
      // by design — the admin datasource is what lets them span tenants.
      e("ExpectedDeliverySweep:select:connector.connector",
          "the expected-delivery sweep (#2274): which connectors of any tenant expect a delivery — ids and tenants "
          + "only; each is then reconciled and judged under its own tenant predicate"),
      e("ProcessManifestStore:select:core.process_manifest",
          "the managed-index pass (#1838): which Entity views any tenant's process watches — an index is per table, not per tenant; "
          + "no row is read back, only the view names"),
      e("LookupFanOut:select:core.process_fanout,core.process_manifest",
          "the lookup fan-out worker (#1834) claims the oldest open work row of ANY tenant (FOR UPDATE SKIP LOCKED); every "
          + "statement after the claim names the row's tenant"),
      e("LookupFanOut:delete:core.process_fanout",
          "the purge of finished fan-out rows is by age, across tenants; a finished row is read by no one"),
      e("RowBaseline:select:core.process_row_watch",
          "the row Process baseline worker (#2287) claims the oldest BASELINING watch of ANY tenant (FOR NO KEY UPDATE "
          + "SKIP LOCKED) with a new token, in one statement: the pick is its first piece (the guard reads the statement "
          + "in the pieces its literals leave, and this one is a select), and the manifest it reads next is the picked "
          + "watch's own Process, by id and tenant (#2292, #2323); every statement after the claim names the watch's tenant"),
      e("RowBaseline:update:core.process_manifest,core.process_row_watch",
          "the same claim's second and third pieces: the manifest read for the picked watch's Process, by its id and "
          + "tenant, and the update of that watch, joined on its process id and tenant (#2292, #2323)"),
      e("RowSubjectSweep:select:core.process_row_watch",
          "the row Process absence sweep (#2287) lists the observing watches of ANY tenant; every statement after it "
          + "names the watch's tenant"),
      e("ProcessClockSweep:select:core.process_manifest,core.process_row_watch",
          "the clock's sweep (#2409) lists the observing watches of ANY tenant whose Process writes now, or is on a "
          + "view with spans (#2455); the manifest is the watch's own, joined on its id and tenant; every statement "
          + "after it names the watch's tenant"),
      e("MetricProcessConsumer:select:core.process_manifest,core.process_watch",
          "the recheck sweep (#2212) takes the open obligations of ANY tenant; every statement after it names the "
          + "watch's tenant"),
      e("AuditDispatcher:select:core.audit_outbox",  "drains every tenant's audit outbox"),
      e("AuditDispatcher:update:core.audit_outbox",  "marks the row that same sweep just drained, by id"),
      e("AuditRetentionPurger:delete:core.audit_event", "operator-wide retention purge, all tenants"),
      e("WebhookDeliveryRetentionPurger:delete:core.webhook_delivery", "operator-wide retention purge, all tenants"),
      e("ConnectorScheduler:select:connector.connector,connector.connector_run",
          "cross-tenant due-run scan; the run it starts binds its own tenant"),
      e("ConnectorEngine:select:connector.connector",
          "whether SEVERAL tenants may ask for a scheduled run's place (#2762), so that one is kept for the others: a "
          + "count of tenants compared with one, and no row nor tenant is read back"),
      e("ConnectorRunDispatcher:select:connector.connector_run",
          "the queue dispatcher (#952): the oldest queued run of ANY tenant, FOR UPDATE SKIP LOCKED; every write it "
          + "makes afterwards is scoped by that run's own tenant_id"),
      e("ConnectorRunDispatcher:select:connector.connector_endpoint,connector.connector_run",
          "the expiry sweep (#952): ends every run queued past lumnik.run-queue.max-age, all tenants, by status "
          + "and age alone, in one statement; the endpoint stamp joins on the ended run's own tenant_id"),
      e("ExportEntryDrainer:select:connector.export_manifest,connector.export_obligation,connector.export_queue_hold,"
              + "connector.export_run",
          "the entry drainer (#2233): the oldest waiting delivery of ANY tenant whose Export has no run in flight, "
              + "no queue held (#2234) and no unit moved under it (#2485); every write after it binds that delivery's "
              + "tenant_id"),
      e("ExportRunDispatcher:select:connector.export_run",
          "the queue dispatcher (#952): the oldest queued export run of ANY tenant; its writes are scoped by tenant_id"),
      e("ExportRunDispatcher:update:connector.export_run",
          "the expiry sweep (#952): ends every export run queued past lumnik.run-queue.max-age, all tenants"),
      e("RunReaper:select:connector.connector,connector.connector_run",
          "recovery of stale Running rows, all tenants; the join reads each run's connector NAME "
          + "for the operator's warning, keyed by that run's own connector_id — it reads one more "
          + "table, not one more tenant. The failing write goes through ConnectorEngine.finalizeRun"),
      e("ExportScheduler:select:connector.export_manifest",
          "cross-tenant due-export scan over definitions only (tenant, name, schedule, created_at); "
          + "the run it starts binds its own tenant and reads rows under RLS"),
      e("SearchIndexRevalidator:select:core.search_index",
          "an Entity is deployment-global, so its re-apply re-checks every tenant's SearchIndex over it "
          + "(#669); it reads definitions only (tenant, name, manifest) and each invalidating UPDATE "
          + "names that row's own tenant_id"),
      e("SchemaCardStore:select:connector.schema_card",
          "cardsListingAnyOrIn (#1538): an Entity is deployment-global, so its re-apply or delete changes the "
          + "cards of every tenant that lists its view; it reads addresses only (tenant_id, scope), and "
          + "each rebuild that follows runs as that card's own tenant and writes by its own tenant_id"),
      e("SearchIndexStore:select:core.search_index",
          "GUARD, the piece of the conditional upserts and deletes that reads the entity a stored row names "
          + "(connector.entity_manifest, deployment-global) inside the statement that carries its own tenant_id predicate; "
          + "the guard reads it alone because a non-literal splits the statement. purgeAllForEntity (#701), a WITH ... "
          + "DELETE ... INSERT, is read as the insert it ends in, which stamps tenant_id"),
      e("SearchProjectionMarkStore:select:core.search_index",
          "tenantsWithValidIndex (#701): SearchProjectionReconciler's cross-tenant fan-out point — it "
          + "must discover EVERY tenant with an active SearchIndex, by definition before any single "
          + "tenant_id is known; validIndexNamesByEntity in the same class is properly tenant_id-scoped "
          + "and does not need this entry on its own"),
      e("SearchProjectionMarkStore:select:core.search_projection_mark",
          "pendingMarkPairsAdmin (#671/#712): SearchProjectionWorker.discoveryTick's own cross-tenant "
          + "fan-out point for every pair that has at least one undrained mark, the exact same shape "
          + "as validIndexNamesByEntityAndTenantAdmin one level up — this SELECT DISTINCT tenant_id, "
          + "search_index is the discovery itself, not a caller-scoped read"),
      e("SearchProjectionMarkStore:update:core.search_projection_mark",
          "the re-mark ON CONFLICT DO UPDATE (design doc §1, #671): its SET clause only refreshes id "
          + "and marked_at, and the row Postgres updates is exactly the ONE the INSERT's own VALUES "
          + "already scoped by the (tenant_id, search_index, mark_kind, canonical_key) unique "
          + "constraint — it can touch no other tenant's row, even though this scanner reads the SET "
          + "fragment in isolation from the INSERT above it, built via a loop that breaks the +-chain "
          + "this guard's own literal-run stitching relies on"),
      e("SearchProjectionStateStore:select:core.search_projection_state",
          "SearchProjectionRunReaper's findBuilding (#671): recovery of stale 'building' rows, all "
          + "tenants; the reaper's own write (degradeIfStillBuilding) is scoped by tenant_id AND "
          + "search_index in the same statement"),
      e("SearchProjectionWorker:select:core.search_index_purge",
          "purgeDrain's fetchUndrainedPurgeRows (§5d, #671): the whole point of D-purge-drain is "
          + "reading the purge table independent of any tenant's currently-valid SearchIndex rows, so "
          + "this cross-tenant scan is the discovery point, not a caller-scoped read — each row's own "
          + "tenant_id is what the per-pair RunLock and every downstream write are keyed by"),
      e("SearchProjectionWorker:delete:core.search_index_purge",
          "purgeDrain's deletePurgeRow (§5d, #671): the drained row is deleted by its own primary key "
          + "(id), already selected under this tenant's own row above — a second tenant_id predicate "
          + "would be redundant, not a missing scope"),
      e("SearchProjectionWorker:update:core.search_index_purge",
          "purgeDrain's starvation-guard touchLastAttempted (code review, #671): same posture as "
          + "deletePurgeRow just above — the row is updated by its own primary key (id), already "
          + "selected under this tenant's own row"),
      e("MetricRefreshStore:select:core.metric_refresh",
          "due() (#2156): the materialised-metric worker claims the due obligations of ANY tenant; each build then runs "
          + "on the default pool bound to that obligation's own tenant, and each ending names it"),
      e("MetricRefreshStore:delete:core.metric_generation",
          "forget/forgetOutside (#2156): a metric's invalidation or materialize: false drops its generations for EVERY "
          + "tenant, keyed by the metric; forgetOutside keeps those of the tenants its universe names"),
      e("MetricRefreshStore:delete:core.metric_refresh",
          "forget/forgetOutside (#2156): the same, for the metric's obligations"),
      e("MetricRefreshStore:select:core.metric_generation,core.metric_refresh",
          "anyOutside (#2156): whether any tenant outside a metric's universe still has a row of it, the sweep's "
          + "question before forgetOutside; it reads existence only"),
      e("MetricJoinWatch:delete:core.metric_join_memory",
          "forget (#2288): an Entity deleted, or its metric joins changed on its apply — the Entity's view is every "
          + "tenant's, so each tenant's memory of its joins goes; refill then writes each tenant's from its own current "
          + "generation (an INSERT stamping that generation's tenant_id)"),
      e("MetricJoinWatch:select:core.metric_point",
          "pointsByKey (#2288): one generation's points by key, read by generation_id — a generation is one tenant's "
          + "(metric_point's foreign key is (generation_id, tenant_id)); the caller names a generation of the tenant it "
          + "writes for"),
      e("EntityViewCompiler:select:core.metric_generation",
          "requestJoinableResults (#2288): whether ANY tenant's current generation of a joined metric was built before "
          + "its points carried a key (V122), the Entity apply's question before it asks a new result of the metric's "
          + "whole universe; it reads existence only, keyed by the metric"),
      e("MetricMaterializeScheduler:select:core.metric_refresh",
          "the sweep (#2156): a metric's pending obligations across its universe, tenant ids only; every obligation "
          + "it writes names its tenant"),
      e("ExportRunReaper:select:connector.export_run",
          "recovery of stale Running export runs, all tenants; the failing write goes through "
          + "ExportRunLedger.fail under that run's own tenant"),
      // Cross-tenant admin surfaces / correlated reads the tenant_id-PREDICATE check surfaced.
      // (EventStreamResource dropped: its SSE query now scopes tenant_id = ?, so it is no longer a
      // deliberate cross-tenant reader — it passes the predicate check like any other statement.)
      e("ScimTokenRepository:select:identity.scim_token",
          "resolves a SCIM token BY its secret hash to ESTABLISH the tenant — the query that "
          + "discovers tenant_id cannot presuppose it"),
      e("DynamicTableRegistry:delete:connector.dynamic_table",
          "purge keyed by a tenant-unique connector UUID; the SELECT and INSERT here ARE scoped"),
      e("DynamicTableRegistry:select:connector.dynamic_table",
          "dependentViews enumerates a connector's tables (keyed by tenant-unique connector UUID, "
          + "like purge) to ask pg_depend which views block the drop — the same tenant-safe key; and "
          + "purge asks whether ANY tenant still registers a table before dropping it (#1186)"),
      e("DynamicTableRegistry:select:connector.connector_run",
          "purge picks a connector's rows in a shared table by its runs, keyed by the tenant-unique "
          + "connector UUID (#1186)"),
      e("WorkflowDormancySweep:select:core.workflow_manifest",
          "the dormancy sweep's cross-tenant scan for which tenants have a workflow to check"),
      e("WorkflowDueSweep:select:core.workflow_manifest",
          "the due sweep's cross-tenant scan for which tenants have a workflow to check"),
      e("EntryBaseline:select:core.workflow_manifest",
          "the entry sweep's cross-tenant scan for which tenants have a workflow with entries (#2232)"),
      e("TenantListResource:select:identity.app_user,identity.org",
          "the superadmin cross-tenant listing — its count sub-queries correlate o.tenant_id = "
          + "t.id per LISTED tenant, they do not scope to the caller (which is the whole point)"),
      e("EntityIdentityRepository:select:core.entity_identity",
          "assertedPartnerRows' set-aside sub-select (#920), a literal of its own because a ternary builds it: it "
          + "correlates me.tenant_id = a.tenant_id, and the outer statement scopes a.tenant_id = ? — the "
          + "correlation, not a missing caller scope. Every other statement in the class carries its own predicate"));

  private static Map.Entry<String, String> e(String k, String v) { return Map.entry(k, v); }

  private static final List<SourceTree> MODULES = List.of(
      SourceTree.of("lumnik-hub", "io/lumnik/hub"),
      SourceTree.of("lumnik-identity", "io/lumnik/identity"));

  private static final Pattern ENABLE_RLS = Pattern.compile(
      "ALTER\\s+TABLE\\s+([a-z_]+\\.[a-z_]+)\\s+ENABLE\\s+ROW\\s+LEVEL\\s+SECURITY",
      Pattern.CASE_INSENSITIVE);
  /** One Java string literal: a text block or a quoted string. */
  private static final String LITERAL = "(?:\"\"\"[\\s\\S]*?\"\"\"|\"(?:[^\"\\\\\\n]|\\\\.)*\")";
  /** A run of such literals joined only by {@code +} — one logical statement built by concatenation. */
  private static final Pattern LITERAL_RUN = Pattern.compile(LITERAL + "(?:\\s*\\+\\s*" + LITERAL + ")*");
  private static final Pattern SQL_VERB = Pattern.compile("\\b(select|insert|update|delete)\\b");
  /** A tenant PREDICATE that scopes to the CALLER: {@code tenant_id = ?} / {@code = :param} /
   *  {@code = current_setting(...)}. Not a bare occurrence (a SELECT list, a RETURNING), and not a
   *  JOIN — {@code tenant_id = d.tenant_id} or {@code = t.id} correlates two tables, it does not
   *  bind the current tenant, so it must NOT count as scoping. */
  private static final Pattern TENANT_PREDICATE =
      Pattern.compile("tenant_id\\s*=\\s*(\\?|:\\w+|current_setting)");
  /** An INSERT stamps a tenant by listing the column: {@code INSERT INTO t (… tenant_id …)}. The
   *  column must be in the INSERT's OWN column list — the first parenthesised group after the
   *  table — not merely somewhere in the statement (a RETURNING clause, a sub-select). */
  private static final Pattern INSERT_STAMPS_TENANT =
      Pattern.compile("insert\\s+into\\s+\\S+\\s*\\(([^)]*)\\)");
  /** {@code tenant_id} as a whole column name inside an INSERT's column list. */
  private static final Pattern TENANT_COLUMN = Pattern.compile("(?<![\\w.])tenant_id(?![\\w])");

  /**
   * The verb of the statement itself: the first one outside every parenthesis once a leading {@code WITH} has opened its
   * CTEs, so {@code WITH pick AS (SELECT …) DELETE …} is a delete and {@code WITH gone AS (DELETE …) INSERT …} an insert.
   * A piece of a statement built from non-literals (its parentheses do not balance) has no such verb: its first is taken.
   */
  private static String outerVerb(String sql) {
    Matcher v = SQL_VERB.matcher(sql);
    if (!v.find()) return "?";
    String first = v.group(1);
    if (!sql.stripLeading().startsWith("with")) return first;
    do {
      int depth = 0;
      for (int i = 0; i < v.start(); i++) depth += sql.charAt(i) == '(' ? 1 : sql.charAt(i) == ')' ? -1 : 0;
      if (depth == 0) return v.group(1);
    } while (v.find());
    return first;
  }

  @Test
  void every_admin_datasource_statement_naming_a_tenanted_table_names_the_tenant() throws IOException {
    Path root = SourceTree.reactorRoot();
    TreeSet<String> tenanted = tenantedTables(root);
    assertThat(tenanted).as("no RLS tables found in any migration — the guard is reading nothing")
        .hasSizeGreaterThan(20);

    // One matcher per tenanted table, compiled once. The non-identifier lookbehind/ahead keeps
    // connector.connector from matching inside connector.connector_run — one is the other's prefix.
    Map<String, Pattern> matcher = new TreeMap<>();
    for (String t : tenanted) matcher.put(t, Pattern.compile("(?<![\\w.])" + Pattern.quote(t) + "(?![\\w])"));

    Set<String> found = new TreeSet<>();
    Set<String> presentFiles = new TreeSet<>();
    for (SourceTree module : MODULES) {
      for (Path p : module.javaFiles()) {
        String file = p.getFileName().toString().replace(".java", "");
        presentFiles.add(file);
        String src = SourceTree.code(Files.readString(p));
        if (!src.contains("@DataSource(\"admin\")") && !src.contains("@DataSource(\"tenancy\")")) continue;

        Matcher run = LITERAL_RUN.matcher(src);
        while (run.find()) {
          String sql = run.group().replaceAll("[\"+]", " ").toLowerCase(Locale.ROOT);
          if (!SQL_VERB.matcher(sql).find()) continue;
          TreeSet<String> named = new TreeSet<>();
          matcher.forEach((t, pat) -> { if (pat.matcher(sql).find()) named.add(t); });
          if (named.isEmpty()) continue;
          // INSERT isolates by STAMPING tenant_id as a column; the other verbs isolate by a
          // predicate. contains("tenant_id") accepted "SELECT tenant_id, name FROM t WHERE x" as
          // scoped when it is not — so require the predicate unless the statement is an INSERT.
          String verb = outerVerb(sql);
          boolean insert = verb.equals("insert");
          boolean scoped;
          if (insert) {
            // tenant_id must be in the INSERT's own column list, not just anywhere in the text.
            Matcher cols = INSERT_STAMPS_TENANT.matcher(sql);
            scoped = cols.find() && TENANT_COLUMN.matcher(cols.group(1)).find();
          } else {
            scoped = TENANT_PREDICATE.matcher(sql).find();
          }
          if (scoped) continue;
          found.add(file + ":" + verb + ":" + String.join(",", named));
        }
      }
    }

    List<String> unexpected = found.stream().filter(k -> !DELIBERATE.containsKey(k)).toList();
    assertThat(unexpected)
        .as("a statement on the BYPASSRLS datasource that names a tenanted table and not tenant_id "
            + "is a read nothing scopes — add the predicate, or move the read to the default "
            + "datasource where RLS holds it; if it is deliberately cross-tenant, name it in "
            + "DELIBERATE with the reason")
        .isEmpty();

    // The open edition prunes closed files with their modules (SCIM with identity's scim package);
    // an exception naming a file that is not in THIS tree is pruned, not stale. Only that tree
    // gets the tolerance, and only for a file that is truly absent — a present file that no
    // longer matches is stale on either tree. In the monorepo every named file must exist.
    boolean openEdition = CLOSED_MODULES.stream().anyMatch(m -> !Files.isDirectory(root.resolve(m)));
    List<String> stale = DELIBERATE.keySet().stream()
        .filter(k -> !found.contains(k))
        .filter(k -> !(openEdition && !presentFiles.contains(k.substring(0, k.indexOf(':')))))
        .toList();
    assertThat(stale)
        .as("an exception that matches nothing: the code moved and the reason did not follow it")
        .isEmpty();
  }

  /** The modules whose migrations declare tenanted tables. */
  private static final List<String> MIGRATION_MODULES = List.of("lumnik-hub", "lumnik-identity", "lumnik-rag");
  /**
   * The closed modules, which the open edition prunes ({@code scripts/extract-open-edition.sh}).
   * This guard runs there too — on the tree the publish ritual proves — and an absent closed
   * module contributes nothing: the code that could name its tables is pruned with it. An absent
   * OPEN module is still the guard reading nothing, and fails.
   */
  private static final Set<String> CLOSED_MODULES = Set.of("lumnik-rag");

  @Test
  void a_closed_module_absent_from_the_tree_contributes_nothing(@TempDir Path root) throws IOException {
    migration(root, "lumnik-hub", "ALTER TABLE core.a ENABLE ROW LEVEL SECURITY;");
    migration(root, "lumnik-identity", "ALTER TABLE identity.b ENABLE ROW LEVEL SECURITY;");

    assertThat(tenantedTables(root)).containsExactly("core.a", "identity.b");
  }

  @Test
  void an_open_module_absent_from_the_tree_fails(@TempDir Path root) throws IOException {
    migration(root, "lumnik-hub", "ALTER TABLE core.a ENABLE ROW LEVEL SECURITY;");

    assertThatThrownBy(() -> tenantedTables(root))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("lumnik-identity");
  }

  private static void migration(Path root, String module, String sql) throws IOException {
    Path dir = Files.createDirectories(root.resolve(module).resolve("src/main/resources/db/migration"));
    Files.writeString(dir.resolve("V1__t.sql"), sql);
  }

  /** Every table any migration under {@code root} put under RLS, qualified, lower-case. */
  private static TreeSet<String> tenantedTables(Path root) throws IOException {
    TreeSet<String> out = new TreeSet<>();
    for (String module : MIGRATION_MODULES) {
      Path migrations = root.resolve(module).resolve("src/main/resources/db/migration");
      if (!Files.isDirectory(migrations)) {
        assertThat(CLOSED_MODULES).as("%s has no migration directory", module).contains(module);
        continue;
      }
      try (Stream<Path> files = Files.walk(migrations)) {
        for (Path sql : files.filter(f -> f.toString().endsWith(".sql")).toList()) {
          Matcher m = ENABLE_RLS.matcher(Files.readString(sql));
          while (m.find()) out.add(m.group(1).toLowerCase(Locale.ROOT));
        }
      }
    }
    return out;
  }
}

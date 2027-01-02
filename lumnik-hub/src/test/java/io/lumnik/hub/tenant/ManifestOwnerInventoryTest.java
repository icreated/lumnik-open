package io.lumnik.hub.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * #2135: the tables with an {@code owner_tenant_id} hold every tenant's manifests, read on the admin datasource, which
 * RLS does not bind. What keeps a tenant to its own rows is the {@link ManifestOwner} condition each query carries. Every
 * statement of main code that reads or writes one of them carries it, or is listed below as hub-wide with its reason: a
 * new query with neither fails here. The tables are read from the migrations (#2730): a new one is covered by being one.
 */
class ManifestOwnerInventoryTest {

  /** A statement, by its Jdbc label (or the constant holding it), that reads across owners on purpose. */
  static final Map<String, String> HUB_WIDE = Map.ofEntries(
      Map.entry("AppRegistrationStore.upsert", "the conflict clause compares the row's owner with EXCLUDED's"),
      Map.entry("AppRegistrationStore#OWN_DEFAULT", "binds owner_tenant_id = ? itself: the tenant's own default only"),
      Map.entry("SavedViewStore.upsert", "the conflict clause compares the row's owner with EXCLUDED's"),
      Map.entry("EntityViewCompiler.apply upsert", "the conflict clause compares the row's owner with EXCLUDED's"),
      Map.entry("EntityRegistry.readTable", "the registry's hub-wide load; EntityRegistry filters per tenant on read"),
      Map.entry("EntityRegistry#FINGERPRINT", "the registry's change check over every row"),
      Map.entry("EntityRegistry.readRow", "the registry's reload of one name, filtered per tenant on read"),
      Map.entry("EntityRegistry#STORED", "the hub's own work, through a binding an apply checked"),
      Map.entry("EntityViewCompiler.storedYaml", "names a view's SQL already joins: compiling it, not reading for a tenant"),
      Map.entry("EntityViewCompiler.holdReader", "locks the rows of the Entities whose views read one applied: names "
          + "the catalogue gave, whoever owns them (#2728)"),
      Map.entry("EntityViewCompiler.owner", "the hub's own work: an entity event, under its exclusive lock, reads the owner "
          + "to judge each metric over it; a compile and Ask's probe read it for the owner's units (#2540)"),
      Map.entry("EntityViewCompiler.ofAnEarlierForm", "the hub's own work after an upgrade: the views to compile again, "
          + "whoever owns them (#2789)"),
      Map.entry("EntityViewCompiler.earlierForm", "the same: one of them by name, its owner read with it"),
      Map.entry("EntityViewCompiler.viewForm", "the same: its form written, under its locks"),
      Map.entry("EntityViewCompiler.movedWith", "an owned Entity's readers are bound to its owner; of a shared one, every "
          + "owner's, each kept for its own tenant by readAgain (#2789)"),
      Map.entry("SearchIndexRevalidator#UPDATE core.search_index SET status",
          "the entity of a SearchIndex row its own tenant holds; names are unique on the hub"),
      Map.entry("SearchIndexStore.storedEntityScopes",
          "the entity of a SearchIndex row its own tenant holds; names are unique on the hub"),
      Map.entry("SearchIndexStore.list", "the entity of a SearchIndex row its own tenant holds; names are unique on the hub"),
      Map.entry("SearchIndexStore.get", "the entity of a SearchIndex row its own tenant holds; names are unique on the hub"),
      Map.entry("SearchIndexStore#GUARD",
          "the scope guard over the entity of a SearchIndex row its own tenant holds; names are unique on the hub"),
      Map.entry("AskToSqlAgent.sharedViews", "the shared ones alone, owner_tenant_id IS NULL, every tenant's to read"),
      Map.entry("EntityViewCompiler.storedMetricEntities", "the entity of each metric whose view the catalogue shows over "
          + "one compiled: which locks to take, whoever owns it"),
      Map.entry("MetricJoinSql.read", "a metric an entity's stored manifest joins, for its view's SQL: its apply checked "
          + "that the owner reads it"),
      Map.entry("MetricViewCompiler.apply upsert", "the conflict clause compares the row's owner with EXCLUDED's"),
      Map.entry("MetricViewCompiler.compileOn definition", "writes the owner of the metric's own row beside its definition"),
      Map.entry("MetricViewCompiler.sameDefinition", "two versions of a metric already resolved for the tenant, by its hub-wide name"),
      Map.entry("MetricViewCompiler.withoutTheirTenant", "the hub's own work after an upgrade: the published views to say "
          + "their tenant, whoever owns them (#2890)"),
      Map.entry("MetricViewCompiler.held", "the same: one of them by name, its row locked and nothing of it read"),
      Map.entry("MetricViewCompiler.recompileSame", "the hub's own recompilation of a metric already read, whoever owns it"),
      Map.entry("MetricViewCompiler.storedEntity", "the entity whose lock an apply takes, before the upsert judges the owner"),
      Map.entry("MetricViewCompiler.storedScope", "the scope the row holds before the upsert, under the metric's lock: used once the upsert has judged the owner"),
      Map.entry("MetricStore.overEntity", "every metric over an entity an apply or a delete compiles again, whoever owns it"),
      Map.entry("MetricStore.markInvalid", "the same: its state written, under its lock"),
      Map.entry("MetricStore.markValid", "the same"),
      Map.entry("MetricStore.held", "whether a row holds the name at all: names are unique on the hub; nothing of it is read"),
      Map.entry("MetricMaterializer.build manifest", "the worker builds a due result: its owner is read with it"),
      Map.entry("MetricMaterializer.publish manifest", "the same: whether the definition it built still stands"),
      Map.entry("MetricMaterializeScheduler.materialised", "the scheduler's list of what may be due, each with its owner"),
      Map.entry("MetricRefreshStore.materialisedOver", "READS_UNIVERSE is this table's own condition: one tenant's metrics, "
          + "the shared ones, none of an archived tenant's"),
      Map.entry("MetricRefreshStore.materialisedFor", "the same condition"),
      Map.entry("UnitsStore.upsert", "one row per owner: the conflict is on owner_tenant_id itself"),
      Map.entry("VitalStore.upsert", "the conflict clause compares the row's owner with EXCLUDED's"),
      Map.entry("VitalStore.unrecorded", "the hub's own work at its start: the unit each vital was written in (#2510)"),
      Map.entry("VitalStore.recordMeasureUnit", "the same: written once, where none is recorded"));

  private static final Path MAIN = Path.of("src/main/java");
  private static final Path MIGRATIONS = Path.of("src/main/resources/db/migration");
  private static final Pattern CREATED = Pattern.compile("CREATE TABLE (?:IF NOT EXISTS )?([\\w.]+)\\s*\\((.*?)\\n\\)",
      Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
  private static final Pattern GIVEN_AN_OWNER = Pattern.compile(
      "ALTER TABLE (?:IF EXISTS )?([\\w.]+)\\s+ADD COLUMN[^;]*\\bowner_tenant_id\\b", Pattern.CASE_INSENSITIVE);
  private static final Pattern TABLE = Pattern.compile("(?:FROM|INTO|UPDATE|JOIN)\\s+(?:"
      + owned().stream().map(Pattern::quote).collect(Collectors.joining("|")) + ")\\b", Pattern.CASE_INSENSITIVE);
  private static final Pattern CONDITION = Pattern.compile("ManifestOwner\\.(?:READS|OWNED_BY|OWNED_ELSEWHERE)\\b");
  private static final Pattern LABEL = Pattern.compile("\"([A-Z]\\w*\\.[^\"]*)\"");
  private static final Pattern CONSTANT = Pattern.compile("String\\s+(\\w+)\\s*=");
  private static final Pattern LITERAL = Pattern.compile("\"([A-Za-z_. ]{1,40})");

  @Test
  void every_statement_over_a_manifest_table_carries_the_owner_or_is_listed() {
    List<String> unlisted = new ArrayList<>();
    for (Statement s : statements()) {
      if (!CONDITION.matcher(s.text()).find() && !HUB_WIDE.containsKey(s.key())) unlisted.add(s.key());
    }
    assertThat(unlisted).as("carry ManifestOwner.READS / OWNED_BY / OWNED_ELSEWHERE, or list it in HUB_WIDE").isEmpty();
  }

  @Test
  void every_listed_statement_still_exists_and_still_lacks_the_condition() {
    Set<String> lacking = new TreeSet<>();
    for (Statement s : statements()) if (!CONDITION.matcher(s.text()).find()) lacking.add(s.key());
    assertThat(lacking).containsAll(HUB_WIDE.keySet());
  }

  /** READS is written once, in ManifestOwner: a hand-written copy, aliased or not, would not be counted above. */
  @Test
  void the_condition_is_written_only_in_manifest_owner() throws IOException {
    Pattern inline = Pattern.compile("owner_tenant_id IS NULL OR");
    try (Stream<Path> files = Files.walk(MAIN)) {
      assertThat(files.filter(p -> p.toString().endsWith(".java") && !p.endsWith("ManifestOwner.java"))
          .filter(p -> inline.matcher(read(p)).find()).map(Path::toString))
          .as("use ManifestOwner.READS / OWNED_BY / OWNED_ELSEWHERE").isEmpty();
    }
  }

  /** The migrations' reader finds the seven tables there are: a scanner that finds none would guard none. */
  @Test
  void the_tables_with_an_owner_are_read_from_the_migrations() {
    assertThat(owned()).contains("connector.app_registration", "connector.entity_manifest", "connector.saved_view",
        "core.metric_definition", "core.metric_manifest", "core.units_manifest", "core.vital_manifest");
  }

  /** Every table a migration creates with an {@code owner_tenant_id}, or gives one. */
  private static Set<String> owned() {
    Set<String> tables = new TreeSet<>();
    try (Stream<Path> files = Files.walk(MIGRATIONS)) {
      for (Path f : files.filter(p -> p.toString().endsWith(".sql")).toList()) {
        String sql = read(f).replaceAll("--.*", "");
        CREATED.matcher(sql).results().filter(m -> m.group(2).contains("owner_tenant_id")).forEach(m -> tables.add(m.group(1)));
        GIVEN_AN_OWNER.matcher(sql).results().forEach(m -> tables.add(m.group(1)));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return tables;
  }

  private static String read(Path p) {
    try {
      return Files.readString(p);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The scanner finds the shapes it must: a call by its label, a constant, a statement with no label. */
  @Test
  void the_scanner_sees_calls_constants_and_bare_statements() {
    assertThat(statements()).extracting(Statement::key)
        .contains("SavedViewStore.list", "AppRegistrationStore#OWN_DEFAULT", "SearchIndexStore#GUARD",
            "NewWriterScopes#READERS", "SearchIndexRevalidator#UPDATE core.search_index SET status");
  }

  /** SQL is not case-sensitive, nor is the scanner: a statement written in lower case is seen too. */
  @Test
  void the_scanner_sees_a_statement_written_in_lower_case() {
    String src = "class X { void f() { Jdbc.query(ds, \"X.lower\", \"select name from connector.entity_manifest\", "
        + "ps -> {}, rs -> rs.getString(1)); Jdbc.query(ds, \"X.join\", \"select 1 from t join connector.saved_view v \""
        + " + \"on true\", ps -> {}, rs -> 1); } }";

    assertThat(statements("X", src)).extracting(Statement::key).containsExactly("X.lower", "X.join");
    assertThat(statements("X", src)).noneMatch(st -> CONDITION.matcher(st.text()).find());
  }

  record Statement(String key, String text) {}

  /** Each Java statement naming a manifest table in SQL: from the previous ; { or } to the next ;. */
  static List<Statement> statements() {
    List<Statement> out = new ArrayList<>();
    try (Stream<Path> files = Files.walk(MAIN)) {
      for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
        out.addAll(statements(f.getFileName().toString().replace(".java", ""), Files.readString(f)));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out;
  }

  /** The statements of one source file. */
  static List<Statement> statements(String cls, String source) {
    List<Statement> out = new ArrayList<>();
    String src = withoutComments(source).replaceAll("\"\\s*\\+\\s*\"", "");   // one literal, wherever the line is cut
    Matcher m = TABLE.matcher(src);
    int lastEnd = -1;
    while (m.find()) {
      if (m.start() < lastEnd) continue;   // the same statement, named twice
      int start = Math.max(Math.max(src.lastIndexOf(';', m.start()), src.lastIndexOf('{', m.start())),
          src.lastIndexOf('}', m.start())) + 1;
      int end = src.indexOf(';', m.end());
      String text = src.substring(start, end);
      out.add(new Statement(key(cls, text), text));
      lastEnd = end;
    }
    return out;
  }

  private static String key(String cls, String text) {
    Matcher label = LABEL.matcher(text);
    if (label.find() && !label.group(1).startsWith("connector.")) return label.group(1);
    Matcher constant = CONSTANT.matcher(text);
    if (constant.find()) return cls + "#" + constant.group(1);
    Matcher literal = LITERAL.matcher(text);
    return cls + "#" + (literal.find() ? literal.group(1).strip() : "?");
  }

  /** Comments out, so a Javadoc naming a table is not a statement and a comment's ; does not end one. */
  private static String withoutComments(String src) {
    return src.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("(?m)^\\s*//.*$", " ").replaceAll("(?m)\\s//[^\"\n]*$", " ");
  }
}

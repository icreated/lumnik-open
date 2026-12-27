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
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * #2135: {@code connector.entity_manifest}, {@code saved_view} and {@code app_registration} hold every tenant's
 * manifests, read on the admin datasource, which RLS does not bind. What keeps a tenant to its own rows is the
 * {@link ManifestOwner} condition each query carries. Every statement of main code that reads or writes one of the
 * three tables carries it, or is listed below as hub-wide with its reason: a new query with neither fails here.
 */
class ManifestOwnerInventoryTest {

  /** A statement, by its Jdbc label (or the constant holding it), that reads across owners on purpose. */
  static final Map<String, String> HUB_WIDE = Map.ofEntries(
      Map.entry("AppRegistrationStore.upsert", "the conflict clause compares the row's owner with EXCLUDED's"),
      Map.entry("AppRegistrationStore#OWN_DEFAULT", "binds owner_tenant_id = ? itself: the tenant's own default only"),
      Map.entry("SavedViewStore.upsert", "the conflict clause compares the row's owner with EXCLUDED's"),
      Map.entry("EntityViewCompiler.apply upsert", "the conflict clause compares the row's owner with EXCLUDED's"),
      Map.entry("EntityRegistry.loadFromDb", "the registry's hub-wide load; EntityRegistry filters per tenant on read"),
      Map.entry("EntityRegistry.fingerprint", "the registry's change check over every row"),
      Map.entry("EntityRegistry.readRow", "the registry's reload of one name, filtered per tenant on read"),
      Map.entry("EntityRegistry.storedHubwide", "the hub's own work, through a binding an apply checked"),
      Map.entry("EntityViewCompiler.storedYaml", "names a view's SQL already joins: compiling it, not reading for a tenant"),
      Map.entry("EntityViewCompiler.holdReader", "locks the rows of the Entities whose views read one applied: names "
          + "the catalogue gave, whoever owns them (#2728)"),
      Map.entry("EntityViewCompiler.owner", "the hub's own work: an entity event, under its exclusive lock, reads the owner "
          + "to judge each metric over it; a compile and Ask's probe read it for the owner's units (#2540)"),
      Map.entry("SearchIndexRevalidator#UPDATE core.search_index SET status",
          "the entity of a SearchIndex row its own tenant holds; names are unique on the hub"),
      Map.entry("SearchIndexStore.storedEntityScopes",
          "the entity of a SearchIndex row its own tenant holds; names are unique on the hub"),
      Map.entry("SearchIndexStore.list", "the entity of a SearchIndex row its own tenant holds; names are unique on the hub"),
      Map.entry("SearchIndexStore.get", "the entity of a SearchIndex row its own tenant holds; names are unique on the hub"),
      Map.entry("SearchIndexStore#GUARD",
          "the scope guard over the entity of a SearchIndex row its own tenant holds; names are unique on the hub"));

  private static final Path MAIN = Path.of("src/main/java");
  private static final Pattern TABLE =
      Pattern.compile("(?:FROM|INTO|UPDATE|JOIN)\\s+connector\\.(?:entity_manifest|saved_view|app_registration)\\b",
          Pattern.CASE_INSENSITIVE);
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
    String src = withoutComments(source);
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

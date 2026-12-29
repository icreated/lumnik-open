package io.lumnik.hub.manifest;

import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import io.lumnik.common.json.Mappers;
import io.lumnik.hub.json.JsonFailures;
import io.lumnik.testkit.sources.SourceTree;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * #1489: the hub reads YAML booleans as YAML 1.2 does — only true/false — and reads YAML in one place.
 */
class HubYamlTest {

  /**
   * #2615: {@code True}, {@code TRUE}, {@code False} and {@code FALSE} are booleans here and text to Jackson 3's YAML,
   * so an apply door refuses them unquoted ({@link HubYaml#unambiguous}). On Jackson 3 this goes red, and the day
   * deletes those four from it: no manifest applied since #2615 carries them.
   */
  /** #2670: SnakeYAML's NumberFormatException on a \\U escape is no YAMLException: the text passes on, for the parser. */
  @Test
  void a_text_snakeyaml_cannot_scan_is_left_to_the_parser() {
    String text = "kind: Entity\nname: \"\\UFFFFFFFF\"\n";
    assertThat(HubYaml.unambiguous(text)).isEqualTo(text);
  }

  @Test
  void only_true_and_false_are_booleans() throws IOException {
    String yaml = "column: no\nstate: OFF\nin: [yes, NO, On, off, Y, n, true, True, TRUE, false, False, FALSE, tRue]\n";
    assertThat(HubYaml.mapper().readTree(yaml).toString()).isEqualTo(
        "{\"column\":\"no\",\"state\":\"OFF\",\"in\":[\"yes\",\"NO\",\"On\",\"off\",\"Y\",\"n\","
            + "true,true,true,false,false,false,\"tRue\"]}");
  }

  record Named(String name) {}

  @Test
  void the_default_mapper_refuses_a_key_the_target_does_not_declare() {
    assertThatThrownBy(() -> HubYaml.mapper().readValue("name: a\nextra: 1\n", Named.class))
        .isInstanceOf(UnrecognizedPropertyException.class);
  }

  @Test
  void the_lenient_mapper_drops_it_and_still_reads_yaml_1_2_booleans() throws IOException {
    assertThat(HubYaml.lenientMapper().readValue("name: a\nextra: 1\n", Named.class)).isEqualTo(new Named("a"));
    assertThat(HubYaml.lenientMapper().readTree("column: no\nflag: true\n").toString())
        .isEqualTo("{\"column\":\"no\",\"flag\":true}");
  }

  record Sized(String unit, int n, List<String> tags) {}

  /**
   * #2498, #2615: {@code ~} and {@code Null} are null here, {@code 0x1F} is 31. Jackson 3's YAML reads all three as
   * text (into an {@code int}, a refusal), and handing it snakeyaml-engine's core schema changes nothing (measured on
   * #2593), so an apply door refuses them unquoted ({@link HubYaml#unambiguous}). On Jackson 3 this goes red, and the
   * day deletes it: no manifest applied since #2615 carries them, and none stored before did (0 of 653 on a live hub).
   */
  @Test
  void nulls_and_hex_read_as_yaml_1_1_reads_them_today() throws IOException {
    assertThat(HubYaml.mapper().readValue("unit: ~\nn: 0x1F\ntags: [a, Null, b]\n", Sized.class))
        .isEqualTo(new Sized(null, 31, Arrays.asList("a", null, "b")));
  }

  /** #2498: the hub's read rules hold on YAML too ({@code Mappers.reading}): a missing primitive is its default. */
  @Test
  void a_missing_primitive_reads_as_its_default() throws IOException {
    assertThat(HubYaml.mapper().readValue("unit: m\n", Sized.class)).isEqualTo(new Sized("m", 0, null));
  }

  /** #2594: the values both doors judge, the hub's and lm's: one list, read by both suites, so they never drift. */
  private static final Path VALUES = Path.of("..", "lm", "internal", "yamlnumbers", "testdata", "values.txt");

  private static Stream<String> values(String verdict) throws IOException {
    return Files.readAllLines(VALUES).stream()
        .filter(line -> line.startsWith(verdict + " "))
        .map(line -> line.substring(verdict.length() + 1));
  }

  static Stream<String> refused() throws IOException {
    return values("refuse");
  }

  static Stream<String> passed() throws IOException {
    return values("pass");
  }

  /** What a refusal says after a value's line and key, the same for every value; {@code values.txt} holds it. */
  static final String READ_APART = words("refusal");
  static final String ALIAS = words("refusal-alias");
  static final String MERGE_KEY = words("refusal-merge");
  static final String ANOTHER = words("refusal-another");
  static final String REST = words("refusal-rest");

  private static String words(String refusal) {
    try {
      return values(refusal).findFirst().orElseThrow();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * #2594, #2615: a value the hub reads one way today and another on Jackson 3, or that {@code lm}'s yaml.v3 reads
   * otherwise, is refused by line and key, with its remedy: the same manifest never means two things. {@code 010} is 8
   * here and text on Jackson 3; {@code True} a boolean here and text there; {@code 08} text here and 8 to lm. The
   * message is the same for every value: where it sits, never what it holds.
   */
  @ParameterizedTest
  @MethodSource("refused")
  void a_value_the_readers_read_apart_is_refused_by_line_and_key(String value) {
    assertThatThrownBy(() -> HubYaml.unambiguous("kind: Entity\nspec:\n  where:\n    code: " + value + "\n"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("line 4, spec.where.code" + READ_APART);
  }

  /** An unquoted secret is not echoed back: the refusal says where it sits, never what it holds. */
  @Test
  void a_refused_value_is_never_echoed() {
    assertThatThrownBy(() -> HubYaml.unambiguous("spec:\n  token: 0x5EC12E7\n  pin: 04711\n"))
        .hasMessageContaining("line 2, spec.token" + READ_APART)
        .hasMessageContaining("line 3, spec.pin" + READ_APART)
        .hasMessageNotContaining("5EC12E7")
        .hasMessageNotContaining("4711");
  }

  /** Read the same both ways, or quoted, or tagged: text or number alike, the value passes untouched. */
  @ParameterizedTest
  @MethodSource("passed")
  void a_value_read_the_same_both_ways_passes(String value) {
    String yaml = "spec:\n  code: " + value + "\n";
    assertThat(HubYaml.unambiguous(yaml)).isSameAs(yaml);
  }

  @Test
  void a_value_in_a_block_is_text_and_passes() {
    String yaml = "spec:\n  code: |\n    010\n";
    assertThat(HubYaml.unambiguous(yaml)).isSameAs(yaml);
  }

  /**
   * A list item is named by its index, a key that is an alias by {@code *}, never its anchor, whose name may say what
   * it holds; any other plain key is text to the parser whatever it looks like, so not judged.
   */
  @Test
  void a_list_item_is_named_by_its_index_an_alias_key_by_a_star_and_a_plain_key_is_not_judged() {
    assertThatThrownBy(() -> HubYaml.unambiguous("010: a\nk: &k b\nlist:\n  - 1\n  - [2, 08]\nm:\n  *k : 010\n"))
        .hasMessageContaining("line 5, list[1][1]" + READ_APART)
        .hasMessageContaining("line 7, m.*" + READ_APART)
        .hasMessageNotContaining("*k")
        .hasMessageNotContaining("line 1");
  }

  /**
   * #2618: an alias reads as its anchor's name here and as the anchored value to lm. It is refused wherever it stands:
   * as a value, as a list item, as a key.
   */
  @Test
  void an_alias_is_refused_as_a_value_an_item_and_a_key() {
    assertThatThrownBy(() -> HubYaml.unambiguous("a: &x foo\nb: *x\nlist:\n  - *x\nm:\n  *x : 1\n"))
        .hasMessage("line 2, b" + ALIAS + "; line 4, list[0]" + ALIAS + "; line 6, m.*" + ALIAS);
  }

  /**
   * #2618: an alias with no anchor before it is an alias all the same: refused by its line and key, its anchor's name
   * never said, as a value or as a key.
   */
  @Test
  void an_alias_with_no_anchor_before_it_is_refused_without_its_name() {
    assertThatThrownBy(() -> HubYaml.unambiguous("a: 1\nb: *private_name\n*private_name : 1\n"))
        .hasMessage("line 2, b" + ALIAS + "; line 3, *" + ALIAS);
  }

  /** #2618: an unquoted {@code <<} is a key here and a merge to lm, refused; quoted, it is a key everywhere. */
  @Test
  void an_unquoted_merge_key_is_refused_and_a_quoted_one_passes() {
    assertThatThrownBy(() -> HubYaml.unambiguous("a: 1\n<<: {b: x}\n")).hasMessage("line 2, <<" + MERGE_KEY);
    String quoted = "a: 1\n\"<<\": {b: x}\n";
    assertThat(HubYaml.unambiguous(quoted)).isSameAs(quoted);
  }

  /** Each refused document, and the refusal it gets: {@code line,path,form} entries turned into the hub's words. */
  static Stream<Arguments> refusedDocs() throws IOException {
    return values("refuse-doc").map(line -> line.split(" => ")).map(doc -> Arguments.of(
        doc[0].replace("\\n", "\n"),
        Arrays.stream(doc[1].split(" ")).map(each -> each.split(","))
            .map(f -> "line " + f[0] + ", " + f[1] + switch (f[2]) {
              case "value" -> READ_APART;
              case "alias" -> ALIAS;
              case "merge" -> MERGE_KEY;
              default -> throw new IllegalArgumentException(f[2]);
            })
            .collect(Collectors.joining("; "))));
  }

  static Stream<String> passedDocs() throws IOException {
    return values("pass-doc").map(doc -> doc.replace("\\n", "\n"));
  }

  /**
   * #2618: the shared structural cases, read by lm's suite too: an alias and a {@code <<} yaml.v3 merges are refused,
   * each by its line, its path and its words, the same on both sides.
   */
  @ParameterizedTest
  @MethodSource("refusedDocs")
  void a_structure_the_readers_read_apart_is_refused_by_line_and_key(String doc, String refusal) {
    assertThatThrownBy(() -> HubYaml.unambiguous(doc)).hasMessage(refusal);
  }

  /** #2618: an anchor alone, a quoted {@code <<} and a {@code !!merge} tag on another key read the same: they pass. */
  @ParameterizedTest
  @MethodSource("passedDocs")
  void a_structure_read_the_same_passes(String doc) {
    assertThat(HubYaml.unambiguous(doc)).isSameAs(doc);
  }

  /**
   * #2706: the mapper reads the first document and no further, a malformed later one included, so a text that holds more
   * is refused: applied, it would leave the rest out in silence. What the later one holds is not judged.
   */
  @ParameterizedTest
  @MethodSource("twoManifests")
  void a_second_manifest_is_refused_by_its_line(int line, String yaml) {
    assertThatThrownBy(() -> HubYaml.unambiguous(yaml)).hasMessage("line " + line + ANOTHER);
  }

  static Stream<Arguments> twoManifests() {
    return Stream.of(
        Arguments.of(3, "code: ok\n---\ncode: ok\n"),
        Arguments.of(3, "code: ok\n---\ncode: 010\n"),
        Arguments.of(5, "code: ok\n...\n---\n# note\n- a\n"),
        Arguments.of(4, "---\ncode: ok\n---\n\"\"\n"),
        Arguments.of(4, "code: ok\n---\n---\ncode: b\n"),
        Arguments.of(3, "code: ok\n---\nkind: [broken\n"),
        Arguments.of(3, "code: ok\n---\n: bad: [\n"));
  }

  /** By the line the first one ends before, whatever broke after it: SnakeYAML gives a bad escape no line. */
  @ParameterizedTest
  @ValueSource(strings = {"code: ok\n---\n\tcode: b\n", "code: ok\n---\n]\n", "code: ok\n...\n]\n", "{code: ok}\n{code: b}\n",
      "code: ok\n---\n\"\\U99999999\"\n"})
  void what_follows_the_first_manifest_and_is_no_yaml_is_refused(String yaml) throws IOException {
    assertThat(HubYaml.mapper().readTree(yaml).get("code").asText()).as("what the mapper reads").isEqualTo("ok");
    assertThatThrownBy(() -> HubYaml.unambiguous(yaml)).hasMessage("line 2" + REST);
  }

  /** The first manifest's own faults are named beside it. */
  @Test
  void a_second_manifest_does_not_hide_the_faults_of_the_first() {
    assertThatThrownBy(() -> HubYaml.unambiguous("code: 010\n---\ncode: b\n"))
        .hasMessageContaining("line 1, code" + READ_APART).hasMessageEndingWith("; line 3" + ANOTHER);
  }

  @ParameterizedTest
  @ValueSource(strings = {"---\ncode: ok\n", "code: ok\n---\n", "code: ok\n...\n", "code: ok\n---\n\n# the end\n",
      "# head\n---\ncode: ok\n...\n# the end\n", "code: |\n  a\n  ---\n  b\n", "%YAML 1.2\n---\ncode: ok\n---\n---\n"})
  void one_manifest_passes_whatever_marks_its_ends(String yaml) {
    assertThat(HubYaml.unambiguous(yaml)).isSameAs(yaml);
  }

  /** Every such value is named, not the first only: an integrator fixes the manifest in one pass. */
  /** #2747: a NUL, in a value or in a key, by its place and never by its text. */
  @Test
  void a_nul_is_refused_where_it_sits() {
    assertThatThrownBy(() -> HubYaml.unambiguous("spec:\n  title: \"a\\0b\"\n  list: [x, \"\\x00\"]\n  \"odd\\u0000key\": 1\n"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("line 2, spec.title: this text holds a NUL character, which the hub cannot store: remove it; "
            + "line 3, spec.list[1]: this text holds a NUL character, which the hub cannot store: remove it; "
            + "line 4, spec.?: this text holds a NUL character, which the hub cannot store: remove it");
    assertThat(HubYaml.unambiguous("title: \"a 0 and a \\\\0\"")).isNotEmpty();
  }

  @Test
  void every_such_value_is_named() {
    assertThatThrownBy(() -> HubYaml.unambiguous("a: 010\nb: ok\nc: True\n"))
        .hasMessageContaining("line 1, a" + READ_APART)
        .hasMessageContaining("line 3, c" + READ_APART);
  }

  /** Up to twenty: the rest are counted, so no text makes the refusal grow without bound. */
  @Test
  void twenty_values_are_named_and_the_rest_counted() {
    String yaml = "l: [" + String.join(", ", Collections.nCopies(21, "010")) + "]\n";
    assertThatThrownBy(() -> HubYaml.unambiguous(yaml))
        .hasMessageContaining("l[19]" + READ_APART)
        .hasMessageNotContaining("l[20]")
        .hasMessageEndingWith("; and 1 more");
  }

  /** A long scalar is judged in one pass, whatever it repeats: no input makes the pattern backtrack. */
  @ParameterizedTest
  @ValueSource(strings = {"1_", "0", "._", "0b_", "0x_", "0o_", "1."})
  void a_long_scalar_is_judged_without_backtracking(String unit) {
    String yaml = "a: " + unit.repeat(50_000) + "x\n";
    assertTimeoutPreemptively(Duration.ofSeconds(1), () -> assertThat(HubYaml.unambiguous(yaml)).isSameAs(yaml));
  }

  /**
   * #2618: a body full of aliases, deep in its nesting, is judged in one pass: a path is built for the twenty named
   * only, not for each alias counted after them.
   */
  @Test
  void a_body_full_of_deep_aliases_is_judged_in_one_pass() {
    String yaml = "a: &a x\nl: " + "[".repeat(90) + "*a, ".repeat(200_000) + "*a" + "]".repeat(90) + "\n";
    assertTimeoutPreemptively(Duration.ofSeconds(1), () -> assertThatThrownBy(() -> HubYaml.unambiguous(yaml))
        .hasMessageEndingWith("; and 199981 more"));
  }

  /**
   * #2739: a text nested deeper than the parser reads is left to the parser, which refuses it: this walk stops at the
   * same depth, since what SnakeYAML's scanner does for a token costs more at each level open (20 s for 200 000).
   */
  @ParameterizedTest
  @ValueSource(strings = {"[", "{", "{a: ", "- ", "? "})
  void a_text_nested_past_what_the_parser_reads_is_left_to_it_at_once(String unit) {
    String yaml = "a: 010\nb:\n  " + unit.repeat(200_000);
    assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
      assertThat(HubYaml.unambiguous(yaml)).isSameAs(yaml);
      Throwable refusal = catchThrowable(() -> HubYaml.mapper().readTree(yaml));
      assertThat(JsonFailures.words(refusal)).isIn("it is too long or too deep to read", "it is not well-formed");
    });
  }

  /** Nor does a text that closes its brackets and opens them again, never past Jackson's own 1000 levels. */
  @Test
  void brackets_opened_again_and_again_are_refused_at_once() {
    String yaml = "a: [" + ("[".repeat(900) + "]".repeat(900) + ",").repeat(1_600) + "]\n";
    assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
      assertThat(HubYaml.unambiguous(yaml)).isSameAs(yaml);
      assertThat(JsonFailures.words(catchThrowable(() -> HubYaml.mapper().readTree(yaml))))
          .isEqualTo("it is too long or too deep to read");
    });
  }

  /** The two stop at one depth: what the parser still reads is still judged. */
  @Test
  void the_deepest_text_the_parser_reads_is_still_judged() throws IOException {
    int most = HubYaml.MAX_DEPTH;
    String deepest = "[".repeat(most) + "010" + "]".repeat(most);
    HubYaml.mapper().readTree(deepest);
    assertThatThrownBy(() -> HubYaml.unambiguous(deepest)).hasMessageContaining(READ_APART);

    String deeper = "[" + deepest + "]";
    assertThatThrownBy(() -> HubYaml.mapper().readTree(deeper)).isInstanceOf(StreamConstraintsException.class);
    assertThat(HubYaml.unambiguous(deeper)).isSameAs(deeper);
  }

  /** A text that is no YAML is the parser's to refuse, in its own words. */
  @Test
  void a_malformed_text_is_left_to_the_parser() {
    String yaml = "a: [1,\n";
    assertThat(HubYaml.unambiguous(yaml)).isSameAs(yaml);
  }

  private static final Pattern JUDGES =
      Pattern.compile("HubYaml\\.(unambiguous|versionDependent)\\(|VersionDependentNumbers\\.judged\\(");

  /**
   * Doors that take a View's YAML and store nothing, a read: the PWA renders a stored View (its {@code yaml_text},
   * read again as it was applied, #2594), and {@code lm view -f} previews a local file the same way. What stores a
   * View is its apply, which is judged.
   */
  private static final Map<String, String> READS_A_VIEW = Map.of(
      "ViewRenderResource", "renders a View, stored or previewed; its apply is judged",
      "ViewDetailResource", "opens a row of a View, stored or previewed; its apply is judged");

  /**
   * #2594, #2615: every door that takes YAML refuses a value the readers read apart: each POST or PUT method whose
   * {@code @Consumes}, its own or its class's, names yaml, read by reflection; its class judges as many times.
   */
  @Test
  void every_door_that_takes_yaml_refuses_a_value_the_readers_read_apart() throws Exception {
    SourceTree tree = SourceTree.of("lumnik-hub", "io/lumnik/hub");
    List<String> doors = new ArrayList<>();
    List<String> offenders = new ArrayList<>();
    Set<String> exempted = new HashSet<>();
    for (Path p : tree.javaFiles()) {
      String name = tree.root().relativize(p).toString().replace('/', '.').replaceFirst("\\.java$", "");
      Class<?> type = Class.forName("io.lumnik.hub." + name, false, getClass().getClassLoader());
      long takes = Arrays.stream(type.getDeclaredMethods()).filter(HubYamlTest::takesYaml).count();
      if (takes == 0) continue;
      doors.add(type.getSimpleName());
      if (READS_A_VIEW.containsKey(type.getSimpleName())) {
        exempted.add(type.getSimpleName());
      } else if (JUDGES.matcher(SourceTree.code(Files.readString(p))).results().count() < takes) {
        offenders.add(name + ": " + takes + " door(s) taking YAML");
      }
    }
    assertThat(doors).as("the guard sees the doors that take YAML")
        .contains("EntityApplyResource", "ConnectorApplyResource", "ConnectorValidatorResource");
    assertThat(offenders).as("judge the body: HubYaml.unambiguous, or VersionDependentNumbers.judged").isEmpty();
    assertThat(exempted).as("an exemption whose door is gone").isEqualTo(READS_A_VIEW.keySet());
  }

  private static boolean takesYaml(Method m) {
    if (!m.isAnnotationPresent(POST.class) && !m.isAnnotationPresent(PUT.class)) return false;
    Consumes consumes = m.isAnnotationPresent(Consumes.class)
        ? m.getAnnotation(Consumes.class) : m.getDeclaringClass().getAnnotation(Consumes.class);
    return consumes != null
        && Arrays.stream(consumes.value()).anyMatch(type -> type.toLowerCase(Locale.ROOT).contains("yaml"));
  }

  private static final Pattern BUILDS_A_READER = Pattern.compile(
      "new\\s+YAMLFactory\\s*\\(|YAMLFactory\\s*\\.\\s*builder\\s*\\(|new\\s+YAMLMapper\\s*\\("
          + "|YAMLMapper\\s*\\.\\s*builder\\s*\\(|new\\s+Yaml\\s*\\(");

  /**
   * The rule held in one place: no other hub source builds a YAML mapper, factory or SnakeYAML reader. One that did
   * would read yes/no/on/off as booleans again, at one door only.
   */
  @Test
  void no_other_hub_source_builds_a_yaml_reader() throws IOException {
    SourceTree tree = SourceTree.of("lumnik-hub", "io/lumnik/hub");
    List<String> offenders = new ArrayList<>();
    for (Path p : tree.javaFiles()) {
      if (p.getFileName().toString().equals("HubYaml.java")) continue;
      String code = SourceTree.code(Files.readString(p));   // comments may name a reader; only code builds one
      if (BUILDS_A_READER.matcher(code).find() || code.contains("org.yaml.snakeyaml")) {
        offenders.add(tree.root().relativize(p).toString());
      }
    }
    assertThat(offenders).as("build YAML mappers through HubYaml").isEmpty();
  }

  /** The guard is not blind: its pattern sees every way the hub ever built one. */
  @Test
  void the_guard_sees_each_way_to_build_a_reader() {
    for (String line : List.of("new ObjectMapper(new YAMLFactory())", "YAMLFactory.builder()", "new YAMLMapper()",
        "YAMLMapper.builder()", "new Yaml().load(body)")) {
      assertThat(BUILDS_A_READER.matcher(line).find()).as(line).isTrue();
    }
    assertThat(BUILDS_A_READER.matcher("HubYaml.builder()").find()).isFalse();
  }
}

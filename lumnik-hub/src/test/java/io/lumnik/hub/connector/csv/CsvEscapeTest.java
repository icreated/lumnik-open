package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.MalformedRecord;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #1877: DisplayTag's CsvView and MySQL's {@code INTO OUTFILE} escape a quote inside a quoted value with a backslash,
 * not by doubling it. {@code parser.escape} says so; without it the first such line desyncs the tokenizer and the rest
 * of the file is never read.
 */
class CsvEscapeTest {

  private static final String EXPORT = String.join("\n",
      "ref,date,customer,part,note,status,amount,qty",
      "RMA-1,28/08/2026,Dubreuil,V-40,\"Client: \\\"pièce jamais reçue\\\", relancé\",En expertise,\"179,80\",69",
      "RMA-2,29/08/2026,Martin,V-41,plain,Clos,\"1 234,50\",3",
      "RMA-3,30/08/2026,Durand,V-42,\"a \\\\ backslash\",Clos,10,1") + "\n";

  private static List<Map<String, Object>> read(Path file, Map<String, Object> parser, List<MalformedRecord> bad)
      throws Exception {
    List<Map<String, Object>> rows = new ArrayList<>();
    var cfg = CsvFileConnectorType.effectiveConfig(file, CsvFileConnectorType.buildParserOverrides(parser));
    new CsvFileReader().readAll(file, cfg, rows::add, bad::add);
    return rows;
  }

  @Test
  void a_backslash_escaped_quote_keeps_its_quote_and_the_file_is_read_to_the_end(@TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("rma.csv"), EXPORT, StandardCharsets.UTF_8);
    List<MalformedRecord> bad = new ArrayList<>();

    List<Map<String, Object>> rows = read(file, Map.of("escape", "\\"), bad);

    assertThat(bad).isEmpty();
    assertThat(rows).extracting(r -> r.get("ref")).containsExactly("RMA-1", "RMA-2", "RMA-3");
    assertThat(rows.get(0).get("note")).isEqualTo("Client: \"pièce jamais reçue\", relancé");
    assertThat(rows.get(0).get("amount")).isEqualTo("179,80");
    assertThat(rows.get(2).get("note")).isEqualTo("a \\ backslash");
  }

  /**
   * #2835: the escape is for the quote, and for itself. Before {@code n}, {@code t}, {@code r}, {@code b} or {@code f}
   * it was read as a line feed, a tab… and a Windows path was rewritten, quoted or not.
   */
  @Test
  void a_windows_path_keeps_every_character(@TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("paths.csv"), String.join("\n",
        "no,path\\name",
        "1,\"C:\\new\\table\"",
        "2,D:\\temp\\bin\\readme.fr",
        "3,\"said \\\"yes\\\" in C:\\\\new\"",
        "4,\\n",
        "5,\"\\\\\\nx\"") + "\n");
    List<MalformedRecord> bad = new ArrayList<>();

    List<Map<String, Object>> rows = read(file, Map.of("escape", "\\"), bad);

    assertThat(bad).isEmpty();
    assertThat(rows).extracting(r -> r.get("path\\name")).containsExactly("C:\\new\\table", "D:\\temp\\bin\\readme.fr",
        "said \"yes\" in C:\\new", "\\n", "\\\\nx");
  }

  /** Before a delimiter, a line end or the end of the file, it is a path's last character. The delimiter is guessed so too. */
  @ParameterizedTest
  @ValueSource(strings = {"\n", "\r\n"})
  void a_path_that_ends_in_a_backslash_keeps_it(String eol, @TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("dirs.csv"), String.join(eol,
        "no,dir,note", "1,C:\\temp\\,x", "2,\"D:\\data\\, see note\",y", "3,z,C:\\new\\", "4,z,D:\\", "5,z,C:\\dir\\"));
    List<MalformedRecord> bad = new ArrayList<>();

    List<Map<String, Object>> rows = read(file, Map.of("escape", "\\"), bad);

    assertThat(bad).isEmpty();
    assertThat(rows).extracting(r -> r.get("dir") + "|" + r.get("note")).containsExactly("C:\\temp\\|x",
        "D:\\data\\, see note|y", "z|C:\\new\\", "z|D:\\", "z|C:\\dir\\");
  }

  /** Any character may be the escape, a letter that Commons CSV reads as a line feed or a tab included: doubled, it is itself. */
  @ParameterizedTest
  @ValueSource(strings = {"^", "\\", "n", "r", "t", "b", "f"})
  void another_escape_character_is_read_the_same_way(String e, @TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("t.csv"),
        "no,v\n1,\"^now 7e8 e\"9e\" ee eeee\"\n2,ee\n3,7e\n4,\"eee\"\"\n".replace("e", e));
    List<MalformedRecord> bad = new ArrayList<>();
    assertThat(read(file, Map.of("escape", e), bad)).extracting(r -> r.get("v"))
        .containsExactly("^now 7e8 \"9\" e ee".replace("e", e), e, "7" + e, e + "\"");
    assertThat(bad).isEmpty();
  }

  /**
   * No character of the file is taken for the hub's own mark: Unicode's reserved ones, the last private ones, whose first half
   * the mark is, and the pairs that hold the half those are moved to. In a value, in a header, beside an escape.
   */
  @ParameterizedTest
  @ValueSource(strings = {"\uFDD0", "\uFDD1", "\uFFFE", "\uDBFF\uDC00", "\uDBFF\uDFFD", "\uDBC0\uDC00", "\uD801\uDC00", "\uD800\uDFFF"})
  void every_character_of_the_file_is_kept(String own, @TempDir Path tmp) throws Exception {
    for (String e : List.of("n", "\\")) {
      Path file = Files.writeString(tmp.resolve("t.csv"),
          "id,A@B\n1,A@B\n2,\"@ee@\"\n3,ee@@\n4,\"@e\"@e\"\"\n5,@\n6,@e\n".replace("e", e).replace("@", own));
      List<MalformedRecord> bad = new ArrayList<>();
      assertThat(read(file, Map.of("escape", e, "encoding", "UTF-8"), bad)).as(e).extracting(r -> r.get("A" + own + "B"))
          .containsExactly(Stream.of("A@B", "@e@", "e@@", "@\"@\"", "@", "@e").map(v -> v.replace("e", e).replace("@", own)).toArray());

      // without a header the names are the manifest's: they never went through the file's reader
      Path bare = Files.writeString(tmp.resolve("bare.csv"), "1,@ee\n".replace("e", e).replace("@", own));
      assertThat(read(bare, Map.of("escape", e, "encoding", "UTF-8", "has_header", false, "columns", List.of("id", "A" + own + "B")), bad))
          .as(e).containsExactly(Map.of("id", "1", "A" + own + "B", own + e));
      assertThat(bad).isEmpty();
    }
  }

  /** The key's validation answers at the apply; a row stored otherwise is refused by the run, not read as if it had none. */
  @Test
  void an_escape_that_is_the_delimiter_is_refused(@TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("t.csv"), "no;v\n1;x\n");
    assertThatThrownBy(() -> read(file, Map.of("escape", ";", "delimiter", ";"), new ArrayList<>()))
        .isInstanceOf(ConfigValidationException.class).hasMessageContaining("escape");
  }

  /** What a line in the dead letters shows is the line, not the hub's own reading of it. */
  @Test
  void a_refused_row_shows_its_values_as_written(@TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("t.csv"), "no,v\n1,C:\\new,too many\n");
    List<MalformedRecord> bad = new ArrayList<>();
    assertThat(read(file, Map.of("escape", "\\"), bad)).isEmpty();
    assertThat(bad).singleElement().satisfies(m -> assertThat(m.rawValues()).containsExactly("1", "C:\\new", "too many"));
  }

  /** Read chunk by chunk: the positions a chunk resumes from are the file's, and an escape may end a buffer. */
  @Test
  void every_chunk_reads_the_same_paths(@TempDir Path tmp) throws Exception {
    StringBuilder text = new StringBuilder("no,path\n");
    for (int i = 0; i < 4_000; i++) text.append(i).append(",\"C:\\new\\").append("n".repeat(1 + i % 17)).append("\\t\"\n");
    Path file = Files.writeString(tmp.resolve("many.csv"), text);
    var reader = GlobReaders.of(file.toString(), CsvFileConnectorType.buildParserOverrides(Map.of("escape", "\\", "encoding", "UTF-8")));
    ConnectorContext run = ReaderTestContexts.newRun();
    ConnectorCursor cursor = ConnectorCursor.empty();
    int seen = 0;
    while (true) {
      ReadResult<Map<String, Object>> read = reader.read(500, cursor, run);
      for (Map<String, Object> row : ReaderTestContexts.rowsOf(read)) {
        assertThat(row.get("path")).isEqualTo("C:\\new\\" + "n".repeat(1 + seen % 17) + "\\t");
        seen++;
      }
      if (!(read instanceof ReadResult.HasMore<Map<String, Object>> more)) break;
      cursor = more.nextCursor();
    }
    assertThat(seen).isEqualTo(4_000);
    assertThat(reader.drainMalformed()).isEmpty();
  }

  @Test
  void headerless_files_honour_it_too(@TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("rma.csv"),
        "RMA-1,\"say \\\"hi\\\", ok\"\nRMA-2,plain\n", StandardCharsets.UTF_8);
    List<MalformedRecord> bad = new ArrayList<>();

    List<Map<String, Object>> rows = read(file,
        Map.of("escape", "\\", "has_header", false, "columns", List.of("ref", "note")), bad);

    assertThat(bad).isEmpty();
    assertThat(rows).extracting(r -> r.get("note")).containsExactly("say \"hi\", ok", "plain");
  }

  @Test
  void without_it_the_file_still_stops_at_the_escaped_quote_line(@TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("rma.csv"), EXPORT, StandardCharsets.UTF_8);
    List<MalformedRecord> bad = new ArrayList<>();

    List<Map<String, Object>> rows = read(file, Map.of(), bad);

    assertThat(rows).hasSizeLessThan(3);
    assertThat(bad).isNotEmpty();
  }

  @Test
  void the_key_reaches_the_config_and_a_blank_one_is_no_escape() {
    assertThat(CsvFileConnectorType.buildParserOverrides(Map.of("escape", "\\")).escape()).isEqualTo('\\');
    assertThat(CsvFileConnectorType.buildParserOverrides(Map.of("escape", "")).escape()).isNull();
    assertThat(CsvFileConnectorType.buildParserOverrides(Map.of()).escape()).isNull();
  }
}

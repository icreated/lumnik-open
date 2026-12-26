package io.lumnik.hub.connector.csv;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.api.types.RunNotes;
import io.lumnik.hub.connector.runtime.OwnedRunScope;
import io.lumnik.hub.connector.transport.LocalRoot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #1885: a guessed encoding is said. ICU has no recogniser for the DOS code pages, so a CP850 file is read as
 * windows-1252 and nothing tells the integrator; a guess over bytes above 0x7F is never certain, and the run says so.
 */
class EncodingGuessTest {

  private static final String FOXPRO = "\"M-0201\",\"Fraiseuse Huré\",20190314,20261002,T,12500.00\n"
      + "\"M-0202\",\"Perceuse à colonne\",19980601,,F,0.00\n";

  private static Path write(Path dir, String name, String text, Charset cs) throws Exception {
    Path f = dir.resolve(name);
    Files.write(f, text.getBytes(cs));
    return f;
  }

  @Test
  void a_dos_code_page_file_is_a_weak_guess(@TempDir Path tmp) throws Exception {
    var guess = EncodingDetector.guess(write(tmp, "dos.csv", FOXPRO, Charset.forName("IBM850")));

    assertThat(guess.weak()).as("ICU cannot recognise CP850: it can only be guessed wrong").isTrue();
    var scope = new OwnedRunScope("test");
    RunNotes.of(scope).note(new CsvFileConnectorType.GuessedEncodingsKey(), CsvFileConnectorType.GuessedEncodings::new)
        .add("dos.csv", guess);
    assertThat(RunNotes.of(scope).sentences()).singleElement().asString()
        .contains("dos.csv", guess.charset().name(), "guessed", "parser.encoding")
        .contains(guess.confidence() + "%")
        .doesNotContain("more file");
  }

  @Test
  void a_file_with_no_byte_above_ascii_has_nothing_to_guess(@TempDir Path tmp) throws Exception {
    var guess = EncodingDetector.guess(write(tmp, "ascii.csv", "id,name\n1,Alpha\n2,Beta\n", StandardCharsets.UTF_8));

    assertThat(guess.weak()).as("every single-byte page reads ASCII the same way").isFalse();
  }

  @Test
  void a_file_that_is_valid_utf8_with_accents_is_not_a_weak_guess(@TempDir Path tmp) throws Exception {
    var guess = EncodingDetector.guess(write(tmp, "utf8.csv", "id;nom\n1;Café crème\n2;Été\n", StandardCharsets.UTF_8));

    assertThat(guess.charset()).isEqualTo(StandardCharsets.UTF_8);
    assertThat(guess.weak()).isFalse();
  }

  @Test
  void a_file_that_announces_its_encoding_with_a_bom_is_not_a_guess(@TempDir Path tmp) throws Exception {
    var guess = EncodingDetector.guess(write(tmp, "utf16.csv", "﻿id;nom\n1;Café\n", StandardCharsets.UTF_16LE));

    assertThat(guess.weak()).as("a byte order mark is a declaration").isFalse();
  }

  private static final String FRENCH = "code;libelle;ville\nA1;Électricité générale;Orléans\nA2;Café crème et thé glacé;Lyon\n"
      + "A3;Fenêtre à double vitrage;Besançon\nA4;Garçon de café;Saint-Étienne\nA5;Noël en été;Genève\n";

  @Test
  void a_clear_latin1_file_is_not_a_weak_guess(@TempDir Path tmp) throws Exception {
    var guess = EncodingDetector.guess(write(tmp, "latin1.csv", FRENCH, StandardCharsets.ISO_8859_1));

    assertThat(guess.weak()).as("accents above 0xC0 and no byte in 0x80-0x9F: nothing suspect").isFalse();
  }

  @Test
  void a_windows_1252_file_with_typographic_quotes_is_not_a_weak_guess(@TempDir Path tmp) throws Exception {
    String text = "id,note\n1,\u201CBonjour\u201D il a dit\n2,l\u2019\u00E9t\u00E9 prochain \u2013 peut-\u00EAtre\n";
    var guess = EncodingDetector.guess(write(tmp, "quotes.csv", text, Charset.forName("windows-1252")));

    assertThat(guess.weak()).as("curly quotes and dashes live in 0x80-0x9F too: they are not accents").isFalse();
  }

  @Test
  void a_dos_file_of_several_lines_is_weak_though_ICU_is_as_sure_of_it_as_of_latin1(@TempDir Path tmp) throws Exception {
    var guess = EncodingDetector.guess(write(tmp, "dos.csv", FRENCH, Charset.forName("IBM850")));

    assertThat(guess.confidence()).as("ICU's confidence does not tell them apart").isGreaterThanOrEqualTo(40);
    assertThat(guess.weak()).as("accents sit in 0x80-0x9F next to letters: windows-1252 has punctuation there").isTrue();
  }

  @Test
  void a_guess_ICU_itself_doubts_is_weak(@TempDir Path tmp) throws Exception {
    var guess = EncodingDetector.guess(write(tmp, "short.csv", "id;nom\n1;Café crème\n2;Été\n", Charset.forName("windows-1252")));

    assertThat(guess.confidence()).isLessThan(25);
    assertThat(guess.weak()).isTrue();
  }

  @Test
  void a_declared_encoding_says_nothing(@TempDir Path tmp) throws Exception {
    Path f = write(tmp, "dos.csv", FOXPRO, Charset.forName("IBM850"));
    var scope = new OwnedRunScope("test");
    var o = CsvFileConnectorType.buildParserOverrides(Map.of("encoding", "IBM850"));

    var cfg = CsvFileConnectorType.effectiveConfig(f, o, scope, "dos.csv");

    assertThat(cfg.encoding().name()).isEqualTo("IBM850");
    assertThat(RunNotes.of(scope).sentences()).isEmpty();
  }

  @Test
  void an_undeclared_weak_guess_is_said_to_the_run_once_per_file(@TempDir Path tmp) throws Exception {
    Path f = write(tmp, "dos.csv", FOXPRO, Charset.forName("IBM850"));
    var scope = new OwnedRunScope("test");
    var o = CsvFileConnectorType.buildParserOverrides(Map.of());

    CsvFileConnectorType.effectiveConfig(f, o, scope, "dos.csv");
    CsvFileConnectorType.effectiveConfig(f, o, scope, "dos.csv");

    List<String> said = RunNotes.of(scope).sentences();
    assertThat(said).hasSize(1);
    assertThat(said.get(0)).contains("dos.csv", "parser.encoding");
  }

  @Test
  void a_local_run_reading_an_undeclared_dos_file_says_it_through_its_scope(@TempDir Path tmp) throws Exception {
    Path f = write(tmp, "machines.csv", "code,label,since\n" + FOXPRO.replace(",20261002", ""), Charset.forName("IBM850"));
    var undeclared = new CsvFileConnectorType.ParserOverrides(null, null, true, true,
        List.of("", "NULL", "null", "#N/A"), null);
    var scope = new OwnedRunScope("test");

    GlobReaders.of(f.toString(), undeclared)
        .read(500, ConnectorCursor.empty(), ReaderTestContexts.of(scope));

    assertThat(RunNotes.of(scope).sentences()).singleElement().asString().contains(GlobReaders.ANYWHERE.named(f), "parser.encoding");
  }

  /** #2656: under a tenant's folder, the note names the file as its manifest writes it, never the server's path. */
  @Test
  void the_note_names_a_local_file_as_its_manifest_writes_it(@TempDir Path tmp) throws Exception {
    Path orders = Files.createDirectories(tmp.resolve("1/orders"));
    LocalRoot tenant = LocalRoot.at(tmp).forTenant(1);
    write(orders, "machines.csv", "code,label,since\n" + FOXPRO.replace(",20261002", ""), Charset.forName("IBM850"));
    var undeclared = new CsvFileConnectorType.ParserOverrides(null, null, true, true,
        List.of("", "NULL", "null", "#N/A"), null);
    var scope = new OwnedRunScope("test");

    new CsvFileConnectorType.CsvGlobCursorReader(tenant, tenant.resolve("orders/machines.csv"), undeclared, false, false)
        .read(500, ConnectorCursor.empty(), ReaderTestContexts.of(scope));

    assertThat(RunNotes.of(scope).sentences()).singleElement().asString()
        .startsWith("orders/machines.csv: the encoding was guessed")
        .doesNotContain(tmp.toString()).doesNotContain(tmp.toRealPath().toString());
  }

  @Test
  void a_thousand_guessed_files_make_one_sentence_with_the_first_file_and_a_count(@TempDir Path tmp) throws Exception {
    var scope = new OwnedRunScope("test");
    var o = CsvFileConnectorType.buildParserOverrides(Map.of());
    for (int i = 0; i < 1000; i++) {
      Path f = write(tmp, "dos-" + i + ".csv", FOXPRO, Charset.forName("IBM850"));
      CsvFileConnectorType.effectiveConfig(f, o, scope, "dos-" + i + ".csv");
      CsvFileConnectorType.effectiveConfig(f, o, scope, "dos-" + i + ".csv");   // a later window of the same file
    }

    List<String> said = RunNotes.of(scope).sentences();

    assertThat(said).as("one sentence for the run, not one per file").hasSize(1);
    assertThat(said.get(0)).contains("dos-0.csv", "parser.encoding", "999 more file(s)")
        .doesNotContain("dos-1.csv");
  }

  /** #2712: an export whose first accent comes after the 8 KB ICU looks at. */
  private static byte[] lateAccents(Charset cs, int asciiBytes) {
    String line = "12345;PLAIN CUSTOMER NAME;LYON\n";
    String head = "id;nom;ville\n" + line.repeat(asciiBytes / line.length() + 1);
    return (head.substring(0, asciiBytes) + FRENCH).getBytes(cs);
  }

  @ParameterizedTest
  @ValueSource(ints = {100, 8_000, 8_192, 9_000, 65_536, 300_000})
  void an_accent_anywhere_in_a_utf8_file_reads_as_utf8(int asciiBytes, @TempDir Path tmp) throws Exception {
    Path f = Files.write(tmp.resolve("late.csv"), lateAccents(StandardCharsets.UTF_8, asciiBytes));

    var guess = EncodingDetector.guess(f);

    assertThat(guess.charset()).isEqualTo(StandardCharsets.UTF_8);
    assertThat(guess.weak()).as("the whole file decodes: nothing is left to guess").isFalse();
  }

  /** Every place a multi-byte character can be cut by the edge of a read, for 2, 3 and 4 bytes. */
  @ParameterizedTest
  @ValueSource(strings = {"é", "€", "😀"})
  void a_character_cut_by_the_edge_of_a_read_is_still_utf8(String character, @TempDir Path tmp) throws Exception {
    for (int edge : List.of(8_192, 65_536)) {
      for (int before = 0; before <= 4; before++) {
        Path f = write(tmp, "cut.csv", "x".repeat(edge - before) + character + "\n", StandardCharsets.UTF_8);
        assertThat(EncodingDetector.guess(f).charset()).as("%d bytes before %d", before, edge)
            .isEqualTo(StandardCharsets.UTF_8);
      }
    }
  }

  @Test
  void a_late_accent_in_windows_1252_reads_as_a_latin_page(@TempDir Path tmp) throws Exception {
    Path f = Files.write(tmp.resolve("late.csv"), lateAccents(Charset.forName("windows-1252"), 20_001));

    var guess = EncodingDetector.guess(f);

    assertThat(Files.readString(f, guess.charset())).contains("Électricité générale", "Saint-Étienne", "Noël en été");
    assertThat(guess.weak()).isFalse();
  }

  @Test
  void a_late_accent_in_a_dos_page_is_said_to_be_a_guess(@TempDir Path tmp) throws Exception {
    Path f = Files.write(tmp.resolve("late.csv"), lateAccents(Charset.forName("IBM850"), 20_000));

    assertThat(EncodingDetector.guess(f).weak()).as("no page above ASCII was seen in the head: the doubt was lost").isTrue();
  }

  @Test
  void a_utf16_file_without_a_mark_keeps_its_guess(@TempDir Path tmp) throws Exception {
    for (Charset cs : List.of(StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE)) {
      // its ASCII letters are valid UTF-8, with a NUL beside each
      assertThat(EncodingDetector.guess(write(tmp, "ascii16.csv", "id;name\n1;Alpha\n2;Beta\n".repeat(20), cs)).charset())
          .isEqualTo(cs);
      assertThat(EncodingDetector.guess(Files.write(tmp.resolve("late16.csv"), lateAccents(cs, 20_001))).charset())
          .isEqualTo(cs);
    }
  }

  /** One accent UTF-8 cannot read, late in a UTF-8 file: still UTF-8, and the reader names that line. */
  @Test
  void a_stray_byte_does_not_turn_a_utf8_file_into_another_page(@TempDir Path tmp) throws Exception {
    byte[] text = lateAccents(StandardCharsets.UTF_8, 20_000);
    byte[] stray = Arrays.copyOf(text, text.length + 1);
    stray[text.length] = (byte) 0xE9;

    assertThat(EncodingDetector.guess(Files.write(tmp.resolve("stray.csv"), stray)).charset())
        .isEqualTo(StandardCharsets.UTF_8);
  }

  @Test
  void a_nul_past_the_head_leaves_a_utf8_file_utf8(@TempDir Path tmp) throws Exception {
    Path f = write(tmp, "nul.csv", "x".repeat(20_000) + "\0" + FRENCH, StandardCharsets.UTF_8);

    assertThat(EncodingDetector.guess(f).charset()).isEqualTo(StandardCharsets.UTF_8);
  }

  /** The whole path of a run: the accent sits in a later chunk than the head the guess used to read. */
  @Test
  void a_run_reads_the_late_accents_of_a_utf8_file_chunk_after_chunk(@TempDir Path tmp) throws Exception {
    Path f = Files.write(tmp.resolve("late.csv"), lateAccents(StandardCharsets.UTF_8, 60_000));
    var undeclared = CsvFileConnectorType.buildParserOverrides(Map.of());
    var ctx = ReaderTestContexts.of(new OwnedRunScope("test"));
    var reader = GlobReaders.of(f.toString(), undeclared);
    List<Map<String, Object>> rows = new ArrayList<>();

    ReadResult<Map<String, Object>> read = reader.read(500, ConnectorCursor.empty(), ctx);
    while (read instanceof ReadResult.HasMore(var chunk, var next)) {
      rows.addAll(chunk);
      read = reader.read(500, next, ctx);
    }
    rows.addAll(((ReadResult.EndOfStream<Map<String, Object>>) read).records());

    assertThat(rows).hasSizeGreaterThan(1_000).extracting(row -> row.get("nom"))
        .contains("Café crème et thé glacé", "Noël en été");
  }

  /** A load the previous version read in a single-byte page and left half-way: its characters are not UTF-8's. */
  @Test
  void a_position_counted_in_another_page_is_resumed_by_its_rows(@TempDir Path tmp) throws Exception {
    Path f = write(tmp, "half.csv", "id;nom\n" + IntStream.range(0, 3_000).mapToObj(i -> i + ";Société Générale n° " + i + "\n")
        .collect(Collectors.joining()), StandardCharsets.UTF_8);
    var ctx = ReaderTestContexts.of(new OwnedRunScope("test"));
    var before = GlobReaders.of(f.toString(), CsvFileConnectorType.buildParserOverrides(Map.of("encoding", "ISO-8859-1")));
    var half = (ReadResult.HasMore<Map<String, Object>>) before.read(700, ConnectorCursor.empty(), ctx);
    var now = GlobReaders.of(f.toString(), CsvFileConnectorType.buildParserOverrides(Map.of()));

    ObjectNode stored = (ObjectNode) half.nextCursor().value().deepCopy();
    for (JsonNode position : List.of(stored, stored.deepCopy().without("encoding"))) {   // the second: as #2712 found it
      var next = (ReadResult.HasMore<Map<String, Object>>) now.read(500, new ConnectorCursor(position, Instant.now()), ctx);
      assertThat(next.records().getFirst()).containsEntry("id", "700").containsEntry("nom", "Société Générale n° 700");
    }
  }

  @Test
  void an_empty_file_is_utf8(@TempDir Path tmp) throws Exception {
    assertThat(EncodingDetector.guess(Files.write(tmp.resolve("empty.csv"), new byte[0])).charset())
        .isEqualTo(StandardCharsets.UTF_8);
  }

  /** The guess reads the whole file, and a run asks for it at every chunk: read once per run, again once it changed. */
  @Test
  void a_run_guesses_a_file_once_until_it_changes(@TempDir Path tmp) throws Exception {
    Path f = write(tmp, "list.csv", FRENCH, StandardCharsets.UTF_8);
    var scope = new OwnedRunScope("test");
    var o = CsvFileConnectorType.buildParserOverrides(Map.of());

    var first = CsvFileConnectorType.guessOnce(f, scope);
    assertThat(CsvFileConnectorType.guessOnce(f, scope)).isSameAs(first);

    write(tmp, "list.csv", FRENCH + FRENCH, Charset.forName("windows-1252"));
    assertThat(CsvFileConnectorType.effectiveConfig(f, o, scope, "list.csv").encoding())
        .isNotEqualTo(StandardCharsets.UTF_8);
  }

  @Test
  void a_declared_encoding_that_is_wrong_still_finds_the_delimiter(@TempDir Path tmp) throws Exception {
    Path f = write(tmp, "latin1.csv", FRENCH, StandardCharsets.ISO_8859_1);
    var o = CsvFileConnectorType.buildParserOverrides(Map.of("encoding", "UTF-8"));

    var cfg = CsvFileConnectorType.effectiveConfig(f, o, new OwnedRunScope("test"), "latin1.csv");

    assertThat(cfg.delimiter()).isEqualTo(';');
  }
}

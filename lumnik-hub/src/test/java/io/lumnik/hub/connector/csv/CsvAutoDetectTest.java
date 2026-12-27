package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.api.types.MalformedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class CsvAutoDetectTest {

  @Test
  void detects_iso8859_1_encoding(@TempDir Path tmp) throws Exception {
    Path file = tmp.resolve("latin1.csv");
    String content = "email,name,country\nalice@example.com,Bénédict,FR\n";
    Files.write(file, content.getBytes(StandardCharsets.ISO_8859_1));

    Charset c = EncodingDetector.detect(file);
    // ICU4J may detect ISO-8859-1 / windows-1252 / similar 8-bit codecs as candidates
    assertThat(c.name()).isIn("ISO-8859-1", "windows-1252", "ISO-8859-2", "ISO-8859-15");
  }

  @Test
  void detects_utf8_encoding(@TempDir Path tmp) throws Exception {
    Path file = tmp.resolve("utf8.csv");
    Files.writeString(file, "email,name\nalice@example.com,Bénédict\n", StandardCharsets.UTF_8);

    Charset c = EncodingDetector.detect(file);
    assertThat(c.name()).isIn("UTF-8", "windows-1252"); // UTF-8 BOM-less may sometimes confuse
  }

  @Test
  void detects_semicolon_delimiter() throws Exception {
    var path = Path.of(getClass().getResource("/csv/customers-semicolon.csv").toURI());
    char d = DelimiterDetector.detect(path, StandardCharsets.UTF_8);
    assertThat(d).isEqualTo(';');
  }

  @Test
  void detects_comma_delimiter_default() throws Exception {
    var path = Path.of(getClass().getResource("/csv/customers-simple.csv").toURI());
    char d = DelimiterDetector.detect(path, StandardCharsets.UTF_8);
    assertThat(d).isEqualTo(',');
  }

  @Test
  void csv_reader_with_auto_config_handles_bom_and_delimiter(@TempDir Path tmp) throws Exception {
    // Create a CSV with BOM + comma delimiter
    String content = "﻿email,name\nalice@example.com,Alice\n";
    Path file = tmp.resolve("bom.csv");
    Files.writeString(file, content, StandardCharsets.UTF_8);

    var reader = new CsvFileReader();
    List<Map<String, Object>> rows = new ArrayList<>();
    reader.readAll(file, null, rows::add);
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0)).containsKey("email").containsEntry("email", "alice@example.com");
    // The header "email" should not have a BOM prefix
    assertThat(rows.get(0).keySet().iterator().next()).isEqualTo("email");
  }

  /** #2699: the header says the delimiter, not the characters inside the values. */
  static Stream<Arguments> filesWithAHeader() {
    return Stream.of(
        arguments("commas in the values of a ; file", ';',
            "ref;libelle;prix\nA1;Vis inox, tete fraisee, M3;0,50\nA2;Ecrou, zingue, M4;1,20\nA3;Rondelle, plate, M5;0,10\n"),
        arguments("a quoted value full of commas", ';', "a;b\n1;x\n2;y\n3;\"p,q,r,s,t,u\"\n"),
        arguments("a quoted ; list in a , file", ',', "a,b\n1,\"p;q;r;s;t\"\n2,y\n"),
        arguments("a bare ; list in a , file", ',', "a,b\n1,p;q;r;s;t\n2,y\n"),
        arguments("a header name that holds a comma", ';', "ref;libelle, court;prix\n1;a;2\n3;b;4\n"),
        arguments("a header name with more commas than the file has ;", ';',
            "code;adresse (rue, ville, cp, pays)\n1;Paris\n2;Lyon\n"),
        arguments("one comma in every line of a wide ; file", ';', "a;b;c, d\n1;2;0,5\n3;4;0,7\n"),
        arguments("a quoted header name that holds the other delimiter", ';', "\"a, b, c, d\";\"e\"\n1;2\n"),
        arguments("a header alone", ';', "a;b;c\n"),
        arguments("tabs", '\t', "a\tb\n1, 2\t3; 4; 5\n"),
        arguments("pipes", '|', "a|b\n1, 2, 3|4\n"),
        arguments("a BOM, then a quote", ';', "\uFEFF\"a, b\";c\n1;2\n"),
        arguments("CRLF, and an empty line first", ';', "\r\na;b\r\n1,5;2,5\r\n"),
        arguments("a line break in a quoted value", ';', "a;b\n\"x,y\n,z,,\";2\n3;4\n"),
        arguments("a quote left open past the header", ';', "a;b\n1;\"p,q,r\n2;s,t,u,v\n"),
        arguments("two columns, decimal commas, a comma in the header", ';', "ref;prix, EUR\n1;0,50\n2;1,20\n"),
        arguments("quoted values, commas in a header name", ';', "ref;dim (L, l, h)\n\"A1\";\"10\"\n\"A2\";\"20\"\n"),
        arguments("a ; too many on every row, commas in a header name", ';',
            "code;adresse (rue, ville)\n1;Paris, 75;\n2;Lyon, 69;\n"),
        arguments("a , file whose header and values hold a ;", ',', "id,nom;prenom,ville\n1,Dupont;Jean,Lyon\n2,Durand;Eve,Metz\n"),
        arguments("the same, one row short of a value", ',',
            "id,nom;prenom,ville\n1,Dupont;Jean,Lyon\n2,Durand;Eve,Metz\n3,Petit;Luc\n"),
        arguments("quotes that enclose another delimiter", ',', "id,\"nom|prenom\"\n1,\"Dupont|Jean\"\n2,\"Durand|Eve\"\n"),
        arguments("an inch mark in a value", ';', "a (L, l, h);b\n1;\"tube 19\"\" acier\"\n2;\"tube 21\"\" acier\"\n"),
        arguments("a sample that ends inside a quoted value", ',',
            "id,nom;prenom,note\n" + "1,Dupont;Jean,\"une note, longue\"\n".repeat(200) + "2,Durand;Eve,\"" + "x".repeat(9_000) + "\"\n"),
        arguments("a , file whose header alone holds a ;", ',', "a,b;c,d\n1,2,3\n4,5,6\n"),
        arguments("a quote the header never closes", ';', "ref;\"libelle;prix\nA1;x;1\nA2;y;2\n"),
        arguments("one column, no delimiter anywhere", ',', "nom\nDupont\n"),
        arguments("nothing", ',', ""),
        arguments("blank lines only", ',', "\n\n"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("filesWithAHeader")
  void the_header_says_the_delimiter(String what, char expected, String content, @TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("f.csv"), content);

    assertThat(DelimiterDetector.detect(file, StandardCharsets.UTF_8)).isEqualTo(expected);
  }

  /** The guess reads the start of the file only: the record it cuts is not one of the table's. */
  @Test
  void a_file_longer_than_the_sample_is_guessed_on_its_start(@TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("f.csv"), "ref;note\n" + "1;a, b, c, d, e\n".repeat(5_000));

    assertThat(DelimiterDetector.detect(file, StandardCharsets.UTF_8)).isEqualTo(';');
  }

  @Test
  void one_column_of_text_keeps_its_commas(@TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("f.csv"), "note\nrouge, vert\nbleu\nun, deux, trois\n");

    List<Map<String, Object>> rows = new ArrayList<>();
    new CsvFileReader().readAll(file, null, rows::add);

    assertThat(rows).extracting(r -> r.get("note")).containsExactly("rouge, vert", "bleu", "un, deux, trois");
  }

  /** A title above the table is not a header of one column: its rows are refused, never landed in one column. */
  @ParameterizedTest
  @ValueSource(strings = {"Export du 26/12\na;b\n1;2\n3;4\n", "Export du 26/12\nSite Lyon\na;b\n1;2\n3;4\n"})
  void a_table_under_a_title_is_refused_row_by_row(String content, @TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("f.csv"), content);

    List<Map<String, Object>> rows = new ArrayList<>();
    List<MalformedRecord> refused = new ArrayList<>();
    new CsvFileReader().readAll(file, null, rows::add, refused::add);

    assertThat(refused).hasSize(3);
    assertThat(rows).allSatisfy(r -> assertThat(r.values()).containsExactly("Site Lyon"));
  }

  /** Without a header, the declared columns say how wide a row is. */
  static Stream<Arguments> filesWithoutAHeader() {
    return Stream.of(
        arguments("as many values as columns", ';', List.of("a", "b", "c"), "1;x, y, z;0,5\n2;p, q, r;0,7\n"),
        arguments("a key;value block first", ';', List.of("a", "b", "c"), "Date;26,12,2026\nSite;Lyon\n1;2;3\n4;5;6\n"),
        arguments("two columns, decimal commas", ';', List.of("ref", "prix"), "A1;0,50\nA2;1,20\n"),
        arguments("one ; at the end of a , file", ',', List.of("ref", "note"), "A1,x\nA2,y\nA3,z;w\n"),
        arguments("one column", ';', List.of("note"), "un\ndeux, trois\nquatre\n"),
        arguments("one column declared, a table found", ';', List.of("note"), "1;2;3\n4;5;6\n"),
        arguments("one odd line of the declared width", ';', List.of("a", "b", "c", "d"), "1;2;3\n7;x, y, z, w;1\n4;5;6\n"),
        arguments("no line of that width", ';', List.of("a", "b", "c", "d"), "1;2\n3;4\n"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("filesWithoutAHeader")
  void without_a_header_the_declared_columns_say_it(String what, char expected, List<String> columns, String content,
                                                    @TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("f.csv"), content);
    var parser = new CsvFileConnectorType.ParserOverrides(null, StandardCharsets.UTF_8, false, true, List.of(), columns, false, null);

    assertThat(CsvFileConnectorType.effectiveConfig(file, parser).delimiter()).isEqualTo(expected);
  }

  /** The reader refuses an escape equal to its delimiter: that one is no candidate. */
  @ParameterizedTest
  @ValueSource(chars = {'|', '\t', ','})
  void an_escape_character_is_no_candidate(char escape, @TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("f.csv"), "a;b\n1;2\n");
    var parser = new CsvFileConnectorType.ParserOverrides(null, StandardCharsets.UTF_8, true, true, List.of(), null, false, escape);

    assertThat(CsvFileConnectorType.effectiveConfig(file, parser).delimiter()).isEqualTo(';');
  }

  /** The escape character is the reader's own: without it, the first value would never close. */
  @Test
  void a_quote_escaped_in_a_value_does_not_hide_the_delimiter(@TempDir Path tmp) throws Exception {
    Path file = Files.writeString(tmp.resolve("f.csv"), "\"tube 19\\\", acier\";b\n1;2\n");
    var parser = new CsvFileConnectorType.ParserOverrides(null, StandardCharsets.UTF_8, true, true, List.of(), null, false, '\\');

    assertThat(CsvFileConnectorType.effectiveConfig(file, parser).delimiter()).isEqualTo(';');
  }
}

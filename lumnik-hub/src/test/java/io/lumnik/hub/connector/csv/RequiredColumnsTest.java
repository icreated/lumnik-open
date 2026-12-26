package io.lumnik.hub.connector.csv;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.mapping.MappingEngine;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2721: which columns a file must bring, from the mapping's own hooks and the Entities over its table. */
@QuarkusTest
class RequiredColumnsTest {

  @Inject MappingEngine engine;

  private RequiredColumns required(String mapping, Set<String> entities, String... optional) throws Exception {
    JsonNode node = mapping == null ? null : new YAMLMapper().readTree(mapping);
    return new RequiredColumns(engine.sourceColumns(node), entities, Set.of(optional));
  }

  @Test
  void aColumnTheMappingReadsAndOneAnEntityReadsAreEachNamedOnce() throws Exception {
    RequiredColumns r = required("cell: [{ parse-number: { column: amount } }, { clean: { columns: [amount] } }]",
        Set.of("amount", "days"));

    assertThatThrownBy(() -> r.check("in/items.csv", List.of("invoice", "days_late")))
        .isInstanceOf(AuthoredRunFailure.class)
        .hasMessage("csv-file: in/items.csv: its header row has no column 'amount', which the mapping reads; no column "
            + "'days', which an Entity reads — no row of the file was loaded. Put the column back in the file, or, if "
            + "the file may come without it, name it in parser.optional_columns");
  }

  @Test
  void aHeaderThatBringsThemPassesWhateverElseItHolds() throws Exception {
    RequiredColumns r = required("cell: [{ parse-number: { column: amount } }]", Set.of("days"));

    assertThatCode(() -> r.check("a.csv", List.of("days", "added", "amount"))).doesNotThrowAnyException();
  }

  @Test
  void anOptionalColumnIsNeverRequired() throws Exception {
    RequiredColumns r = required("cell: [{ clean: { columns: [note] } }]", Set.of("phone"), "note", "phone");

    assertThatCode(() -> r.check("a.csv", List.of("id"))).doesNotThrowAnyException();
  }

  /** What the mapping adds, renames or drops is not the file's to bring under that name; what it reads for it is. */
  @ParameterizedTest
  @CsvSource(delimiter = '|', textBlock = """
      row: [{ map-columns: { rename: { Nom: name } } }]                                    | name | Nom | true
      row: [{ map-columns: { rename: { Nom: name } } }]                                    | name | name | true
      row: [{ map-columns: { rename: { Nom: name } } }]                                    | name | nom | false
      row: [{ map-columns: { drop: [secret] } }]                                           | name | name | false
      row: [{ map-columns: { drop: [secret] } }]                                           | secret | secret | true
      row: [{ defaults: { origin: erp } }]                                                 | origin | id | true
      cell: [{ default: { column: note, value: none } }]                                   | note | id | true
      cell: [{ split: { column: full, into: [first, last], separator: "-" } }]             | last | full | true
      row: [{ coalesce: { column: name, from: [nom, libelle] } }]                          | name | libelle | true
      row: [{ coalesce: { column: name, from: [nom, libelle] } }]                          | name | name | true
      row: [{ coalesce: { column: name, from: [nom, libelle] } }]                          | name | id | false
      dataset: [{ require-headers: { columns: [a], any-of: [b, c] } }]                     | a | a;c | true
      dataset: [{ require-headers: { columns: [a], any-of: [b, c] } }]                     | a | a | false
      """)
  void theMappingIsWalkedInRunOrder(String mapping, String entity, String header, boolean passes) throws Exception {
    RequiredColumns r = required(mapping, Set.of(entity));

    if (passes) assertThatCode(() -> r.check("a.csv", List.of(header.split(";")))).doesNotThrowAnyException();
    else assertThatThrownBy(() -> r.check("a.csv", List.of(header.split(";")))).isInstanceOf(CsvHeaderRefusedException.class);
  }

  /** After a script, which may add any column, only what is read before it is known to come from the file. */
  @Test
  void aScriptMayAddWhatAnEntityReads() throws Exception {
    RequiredColumns r = required("row: [{ validate-row: { required: [id] } }]\n"
        + "cell: [{ kotlin: { script: any.kts, column: id } }]", Set.of("computed"));

    assertThatCode(() -> r.check("a.csv", List.of("id"))).doesNotThrowAnyException();
    assertThatThrownBy(() -> r.check("a.csv", List.of("ident"))).hasMessageContaining("'id'")
        .message().doesNotContain("computed");
  }

  @Test
  void aFileWithoutAHeaderIsNotJudged() {
    assertThatCode(() -> RequiredColumns.NONE.check("a.csv", List.of())).doesNotThrowAnyException();
    assertThat(RequiredColumns.NONE).isNotNull();
  }

  /**
   * #2759 review: a column the mapping dropped is no longer there for a coalesce after it. Counted as one it could still
   * read, it let through a file without the only column that would have filled the target.
   */
  @ParameterizedTest
  @CsvSource(delimiter = '|', textBlock = """
      legacy_name               | false
      legacy_name;customer_name | true
      legacy_name;name          | true
      """)
  void aDroppedColumnIsNoCandidateOfACoalesceAfterIt(String header, boolean passes) throws Exception {
    RequiredColumns r = required("row: [{ map-columns: { drop: [legacy_name] } }, "
        + "{ coalesce: { column: name, from: [legacy_name, customer_name] } }]", Set.of("name"));

    if (passes) assertThatCode(() -> r.check("a.csv", List.of(header.split(";")))).doesNotThrowAnyException();
    else assertThatThrownBy(() -> r.check("a.csv", List.of(header.split(";"))))
        .hasMessageContaining("'customer_name', 'name'").message().doesNotContain("legacy_name");
  }

  /** A column the mapping made before the coalesce fills it, whatever the file brings; one renamed away does not. */
  @Test
  void aColumnMadeBeforeTheCoalesceIsACandidateAndOneRenamedAwayIsNot() throws Exception {
    RequiredColumns made = required("row: [{ defaults: { origin: erp } }, "
        + "{ coalesce: { column: name, from: [origin, customer_name] } }]", Set.of());
    assertThatCode(() -> made.check("a.csv", List.of("id"))).doesNotThrowAnyException();

    RequiredColumns renamed = required("row: [{ map-columns: { rename: { legacy_name: old } } }, "
        + "{ coalesce: { column: name, from: [legacy_name, customer_name] } }]", Set.of());
    assertThatThrownBy(() -> renamed.check("a.csv", List.of("legacy_name"))).hasMessageContaining("'customer_name'");
  }
}

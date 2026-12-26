package io.lumnik.hub.ask;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.extraction.spi.ask.NoSchemaException;
import io.lumnik.extraction.spi.ask.SchemaCard;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class SchemaCardStoreReadCardTest {

  /** #2670: the reason a stored card cannot be read is said in words; Jackson's text stays the cause, for the log. */
  @Test
  void a_card_of_the_wrong_shape_is_refused_in_words_and_keeps_its_cause() {
    NoSchemaException e = catchThrowableOfType(NoSchemaException.class,
        () -> SchemaCardStore.readCard("desk", "{\"scope\":\"desk\",\"tables\":\"x\"}"));

    assertThat(e).hasMessageContaining("(\"tables\" has the wrong type)")
        .hasCauseInstanceOf(JacksonException.class);
    assertThat(e.getMessage()).doesNotContain("java.", "io.lumnik", "Cannot");
  }

  /** A card with no tables, or a table with no columns, is refused when it is read, not where a reader walks it. */
  @Test
  void a_card_missing_a_list_every_reader_walks_is_refused_when_read() {
    assertThatThrownBy(() -> SchemaCardStore.readCard("desk", "{\"scope\":\"desk\"}"))
        .isInstanceOf(NoSchemaException.class).hasMessageContaining("tables must be a list with no null in it");
    assertThatThrownBy(() -> SchemaCardStore.readCard("desk", "{\"scope\":\"desk\",\"tables\":[{\"name\":\"connector.t\"}]}"))
        .isInstanceOf(NoSchemaException.class).hasMessageContaining("columns must be a list with no null in it");
    assertThatThrownBy(() -> SchemaCardStore.readCard("desk", "{\"scope\":\"desk\",\"tables\":[null]}"))
        .isInstanceOf(NoSchemaException.class).hasMessageContaining("tables must be a list with no null in it");
  }

  /** #2315: a later hub's new field on a card must not break this one's read of it. */
  @Test
  void a_card_with_a_property_this_hub_does_not_know_still_reads() throws Exception {
    var column = new SchemaCard.Column("open_amount", "numeric", "open_amount");
    var table = new SchemaCard.Table("connector.v_x", "X", List.of(column), null, List.of(), false, List.of(), List.of(),
        List.of(), List.of(), List.of(new SchemaCard.Composed("part", "words", List.of(), "open_amount / 2")));
    var tree = new ObjectMapper().readTree(SchemaCardStore.json(new SchemaCard("desk", List.of(table))));
    ((ObjectNode) tree).put("fromALaterHub", 1);
    ((ObjectNode) tree.get("tables").get(0)).put("fromALaterHub", "x");
    ((ObjectNode) tree.get("tables").get(0).get("composed").get(0)).put("fromALaterHub", true);
    SchemaCard read = SchemaCardStore.readCard("desk", tree.toString());
    assertThat(read.tables().get(0).composed().get(0).formula()).isEqualTo("open_amount / 2");
  }
}

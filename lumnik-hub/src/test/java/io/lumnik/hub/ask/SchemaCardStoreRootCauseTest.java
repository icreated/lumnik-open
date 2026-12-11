package io.lumnik.hub.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.extraction.spi.ask.SchemaCard;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class SchemaCardStoreRootCauseTest {

  @Test
  void the_root_cause_message_is_the_innermost_sentence() {
    var root = new IllegalArgumentException("table name \"\" is not a name");
    assertThat(SchemaCardStore.rootCauseMessage(new RuntimeException("wrapper", root)))
        .isEqualTo("table name \"\" is not a name");
  }

  /** {@code initCause} refuses only self-causation: A→B→A is constructible, and the walk must end on it (#1289). */
  @Test
  void a_cyclic_cause_chain_still_returns() {
    var a = new RuntimeException("a");
    var b = new RuntimeException("b", a);
    a.initCause(b);
    String message = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> SchemaCardStore.rootCauseMessage(a));
    assertThat(message).isIn("a", "b");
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

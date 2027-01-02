package io.lumnik.hub.connector.mapping.spec;

import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2893: a run names its table here, whatever door stored the connector, or none since it became a rule. */
class MappingTargetNameTest {

  @Test
  void aTablePostgresWouldCutIsRefusedByName() {
    String name = "t_" + "a".repeat(62);

    assertThatThrownBy(() -> table(name)).isInstanceOf(ConfigValidationException.class)
        .hasMessage("the hub table connector." + name + " has 64 bytes, and PostgreSQL keeps 63 of a name — give it a shorter name");
  }

  @Test
  void theLongestNamePostgresKeepsIsATable() {
    assertThat(table("t_" + "a".repeat(61)).name()).hasSize(63);
  }

  private static MappingTarget.Table table(String name) {
    return new MappingTarget.Table("connector", name, true, MappingTarget.OnConflict.SKIP, List.of());
  }
}

package io.lumnik.hub.entity;

import io.lumnik.hub.testsupport.SharedEntities;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** What a test gets from {@link SharedEntities#store}: an Entity that outlives a reading of the table, and nothing to upgrade. */
@QuarkusTest
class SharedEntitiesIT {

  private static final String YAML = "kind: Entity\nname: SharedStored\nmatch: [code]\nsources:\n  - table: t_a\n    map: { code: code }\n";

  @Inject EntityRegistry registry;
  @Inject EntityViewCompiler views;

  @AfterEach
  void clean() {
    SharedEntities.remove("SharedStored");
  }

  @Test
  void a_stored_entity_outlives_a_reading_of_the_table_until_it_is_removed() {
    SharedEntities.store(YAML, null);
    registry.loadFromDb();
    assertThat(registry.findHubwide("SharedStored")).isNotNull();

    SharedEntities.remove("SharedStored");
    assertThat(registry.findHubwide("SharedStored")).isNull();
    registry.loadFromDb();
    assertThat(registry.findHubwide("SharedStored")).isNull();
  }

  /** It has no view, or one the test wrote by hand: the upgrade would compile it again over that one (#2789). */
  @Test
  void a_stored_entity_waits_for_no_upgrade_of_its_view() {
    SharedEntities.store(YAML, null);
    assertThat(views.ofAnEarlierForm()).doesNotContain("sharedstored");

    SharedEntities.store(YAML + "# again\n", null);
    assertThat(views.ofAnEarlierForm()).as("stored again").doesNotContain("sharedstored");
  }
}

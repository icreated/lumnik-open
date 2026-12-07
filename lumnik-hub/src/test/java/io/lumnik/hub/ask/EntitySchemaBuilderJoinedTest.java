package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.hub.entity.EntityManifest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** #2288: when an Entity's rows are a joined metric's groups, said for the guards — whatever the Entity matches on. */
class EntitySchemaBuilderJoinedTest {

    private static final EntityManifest.MetricJoin BY_CUSTOMER = new EntityManifest.MetricJoin("open",
        Map.of("code", "code"), Map.of("total", "open_amount"));

    private static EntityManifest entity(List<String> match) {
        return new EntityManifest("Entity", "Customer", null, match,
            List.of(new EntityManifest.Source("t_customers", Map.of("code", "code"))), List.of("desk"), null, Map.of(),
            null, List.of(), null, List.of(), List.of(BY_CUSTOMER));
    }

    @Test
    void rowsMatchedOnTheJoinsKeyAreItsGroups() {
        assertThat(EntitySchemaBuilder.rowPerGroup(entity(List.of("code")), BY_CUSTOMER)).isTrue();
        assertThat(EntitySchemaBuilder.rowPerGroup(entity(List.of("code", "site")), BY_CUSTOMER)).isFalse();
    }

    /** A resolution: Entity matches on nothing declared: its rows are never said to be the groups, and nothing throws. */
    @Test
    void anEntityWithoutAMatchIsNotOneRowPerGroup() {
        assertThat(EntitySchemaBuilder.rowPerGroup(entity(null), BY_CUSTOMER)).isFalse();
    }
}

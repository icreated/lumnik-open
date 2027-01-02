package io.lumnik.hub.event;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** #2896: which patterns no event of this hub can match, over the catalogue the hub ships. */
class EventRegistryTest {

    private static final EventRegistry REGISTRY = new EventRegistry();

    @BeforeAll
    static void scan() {
        REGISTRY.scan();
    }

    @ParameterizedTest
    @ValueSource(strings = {"connector.run.failed", "connector.run.*", "connector.*", "org.created", "data.row.changed",
        "notification.mail.given-up", "decision.*", "decision.litige-ouvert", "decision.dormant.*", "decision.overdue.orders",
        "workflow.*", "workflow.entered.*", "workflow.entered.orders.*", "workflow.entered.orders.shipped",
        "workflow.undeclared.*", "workflow.undeclared.orders"})
    void a_pattern_an_event_can_match_says_nothing(String pattern) {
        assertThat(REGISTRY.nothingPublishes(pattern)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"connector.run.fail", "connector.run.failed.*", "conector.*", "connector", "connector.run",
        "Connector.run.failed", " connector.run.failed", "decision", "decision.", "decisions.*", "workflow.entered",
        "workflow.undeclared", "workflow.enter.*", "repair.completed"})
    void a_pattern_no_event_can_match_is_named(String pattern) {
        assertThat(REGISTRY.nothingPublishes(pattern)).hasValueSatisfying(said -> assertThat(said)
            .contains("'" + pattern + "'", "GET /api/platform/events", "hook"));
    }
}

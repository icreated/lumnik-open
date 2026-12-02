package io.lumnik.hub.event;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** #2258: what a dead letter keeps of a failure names no Java class. */
class EventDeadLettersDescribeTest {

    @Test
    void a_failure_outside_the_database_names_no_class() {
        assertThat(EventDeadLetters.describe(new IllegalStateException("row 42 says secret")))
            .isEqualTo("a failure outside the database");
    }
}

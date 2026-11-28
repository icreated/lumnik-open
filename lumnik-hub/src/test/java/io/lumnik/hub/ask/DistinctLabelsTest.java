package io.lumnik.hub.ask;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** A repeated result-column name is made distinct, never dropped (#2118). */
class DistinctLabelsTest {

    @Test
    void distinct_names_are_kept_as_they_are() {
        assertThat(AskToSqlAgent.distinctLabels(List.of("entry", "debit", "credit")))
            .containsExactly("entry", "debit", "credit");
    }

    @Test
    void a_repeated_name_takes_the_next_free_suffix() {
        assertThat(AskToSqlAgent.distinctLabels(List.of("entry", "sum", "sum", "sum")))
            .containsExactly("entry", "sum", "sum_2", "sum_3");
    }

    @Test
    void a_suffix_never_takes_a_name_the_query_returns() {
        assertThat(AskToSqlAgent.distinctLabels(List.of("sum", "sum", "sum_2")))
            .containsExactly("sum", "sum_3", "sum_2");
        assertThat(AskToSqlAgent.distinctLabels(List.of("name", "name_2", "name", "name")))
            .containsExactly("name", "name_2", "name_3", "name_4");
    }
}

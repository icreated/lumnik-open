package io.lumnik.hub.export.run;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunCauseTest {

    private static final Instant T = Instant.parse("2026-11-30T02:00:00Z");

    @Test
    void a_trigger_and_its_occurrence_rebuild_the_cause() {
        assertThat(RunCause.of(ExportTrigger.MANUAL, null)).isEqualTo(new RunCause.Manual());
        assertThat(RunCause.of(ExportTrigger.SCHEDULE, T)).isEqualTo(new RunCause.Scheduled(T));
    }

    @Test
    void a_scheduled_cause_needs_its_slot() {
        assertThatThrownBy(() -> RunCause.of(ExportTrigger.SCHEDULE, null))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void each_cause_names_its_trigger() {
        assertThat(new RunCause.Manual().trigger()).isEqualTo(ExportTrigger.MANUAL);
        assertThat(new RunCause.Scheduled(T).trigger()).isEqualTo(ExportTrigger.SCHEDULE);
    }

    @Test
    void an_entry_run_is_rebuilt_from_its_delivery_not_from_two_columns() {
        assertThat(new RunCause.Entered(42, "L-42", 1, T).trigger()).isEqualTo(ExportTrigger.ENTRY);
        assertThatThrownBy(() -> RunCause.of(ExportTrigger.ENTRY, null))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void the_old_request_shape_carries_its_cause() {
        ExportRunRequest request = new ExportRunRequest(1, "x", ExportTrigger.SCHEDULE, 7L, T, T, 1, null);

        assertThat(request.cause()).isEqualTo(new RunCause.Scheduled(T));
        assertThat(request.occurrence()).isEqualTo(T);
        assertThat(request.trigger()).isEqualTo(ExportTrigger.SCHEDULE);
        assertThat(request.actorId()).isEqualTo(7L);
    }

    @Test
    void publishedIsTheMetricTrigger() {
        RunCause cause = new RunCause.Published("coverage");
        assertThat(cause.trigger()).isEqualTo(ExportTrigger.METRIC);
        assertThat(RunCause.occurrenceOf(cause)).isNull();
    }
}

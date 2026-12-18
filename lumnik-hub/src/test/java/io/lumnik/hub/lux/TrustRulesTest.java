package io.lumnik.hub.lux;

import io.lumnik.hub.connector.delivery.DeliveryFact.State;

import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class TrustRulesTest {

    private static final Instant STREAK = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant JUDGED = Instant.parse("2026-12-02T00:00:00Z");
    private static final Instant RUN_END = Instant.parse("2026-12-03T00:00:00Z");
    private static final UUID WRITER = UUID.fromString("00000000-0000-0000-0000-0000000000c1");

    private static EndpointFacts facts(State delivery, boolean everAttested, String lastRunStatus) {
        return facts(delivery, everAttested, lastRunStatus, false);
    }

    private static EndpointFacts facts(State delivery, boolean everAttested, String lastRunStatus, boolean rowsLost) {
        return facts(delivery, everAttested, lastRunStatus, rowsLost, false);
    }

    private static EndpointFacts facts(State delivery, boolean everAttested, String lastRunStatus, boolean rowsLost,
                                       boolean encodingGuessed) {
        return facts(delivery, everAttested, lastRunStatus, rowsLost, encodingGuessed, false);
    }

    private static EndpointFacts facts(State delivery, boolean everAttested, String lastRunStatus, boolean rowsLost,
                                       boolean encodingGuessed, boolean cellsLost) {
        return new EndpointFacts("endpoint:c/e", WRITER, List.of("metric:m", "endpoint:c/e"), delivery, STREAK,
                "Europe/Paris", JUDGED, lastRunStatus, RUN_END, everAttested, rowsLost, encodingGuessed, cellsLost);
    }

    /**
     * #2470: a value the source carried and a run emptied stays missing until the source is read again whole or a person
     * accepts it, whatever ran since: unknown, never attested, after the guessed encoding and before the delivery.
     */
    @Test
    void aStreamWithEmptiedCellsIsNeverAttested() {
        List<TrustReason> reasons = TrustRules.reasons(facts(State.HEALTHY, true, "Completed", false, true, true));
        assertThat(reasons).extracting(TrustReason::code)
                .containsExactly("content.encoding-unproven", "content.cells-lost", "delivery.healthy");
        assertThat(reasons.get(1).state()).isEqualTo(TrustState.UNKNOWN);
        assertThat(reasons.get(1).component()).isEqualTo("endpoint:c/e");
        assertThat(TrustRules.state(TrustRules.reasons(facts(State.HEALTHY, true, "Completed", false, false, true)), 1))
                .isEqualTo(TrustState.UNKNOWN);
        assertThat(TrustRules.state(TrustRules.reasons(facts(State.MISSED, true, "Failed", false, false, true)), 1))
                .as("never hides a failed run").isEqualTo(TrustState.FAILED);
    }

    /**
     * #2442: rows read under a guessed encoding stay in the stream until it is read again whole under a declared one,
     * whatever ran since: unknown, never attested, after the rows lost and before the delivery.
     */
    @Test
    void aStreamReadUnderAGuessedEncodingIsNeverAttested() {
        List<TrustReason> reasons = TrustRules.reasons(facts(State.HEALTHY, true, "Completed", true, true));
        assertThat(reasons).extracting(TrustReason::code)
                .containsExactly("content.rows-lost", "content.encoding-unproven", "delivery.healthy");
        assertThat(reasons.get(1).state()).isEqualTo(TrustState.UNKNOWN);
        assertThat(reasons.get(1).component()).isEqualTo("endpoint:c/e");
        assertThat(TrustRules.state(reasons, 1)).isEqualTo(TrustState.UNKNOWN);
        assertThat(TrustRules.state(TrustRules.reasons(facts(State.MISSED, true, "Failed", false, true)), 1))
                .as("never hides a failed run").isEqualTo(TrustState.FAILED);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
        "HEALTHY, true, ATTESTED, delivery.healthy",
        "MISSED, true, LATE, delivery.missed",
        "SUSPENDED, true, UNWATCHED, delivery.suspended",
        "UNCHECKED, true, UNKNOWN, delivery.unchecked",
        "null, true, UNWATCHED, expectation.none",
        "HEALTHY, false, UNKNOWN, attestation.none",
        "null, false, UNKNOWN, attestation.none"})
    void eachEndpointFactGivesItsReason(State delivery, boolean everAttested, TrustState state, String code) {
        List<TrustReason> reasons = TrustRules.reasons(facts(delivery, everAttested, "Succeeded"));
        assertThat(reasons).hasSize(1);
        assertThat(reasons.get(0).code()).isEqualTo(code);
        assertThat(reasons.get(0).state()).isEqualTo(state);
        assertThat(reasons.get(0).component()).isEqualTo("endpoint:c/e");
        assertThat(reasons.get(0).writer()).as("the stream's connector, as the reader found it").isEqualTo(WRITER);
        assertThat(reasons.get(0).path()).containsExactly("metric:m", "endpoint:c/e");
    }

    /** A delivery state this hub does not read fails closed: unknown, with its reason — never {@code delivery.healthy}. */
    @ParameterizedTest
    @CsvSource({"true", "false"})
    void anUnreadableDeliveryIsUnknownNeverHealthy(boolean everAttested) {
        List<TrustReason> reasons = TrustRules.reasons(facts(State.UNREADABLE, everAttested, null));
        assertThat(reasons).extracting(TrustReason::code).containsExactly("evaluation.error");
        assertThat(reasons.get(0).state()).isEqualTo(TrustState.UNKNOWN);
        assertThat(reasons.get(0).component()).isEqualTo("endpoint:c/e");
    }

    /** The states' order is the trust each gives an attested stream: the worst of a writer's endpoints is the greatest. */
    @Test
    void theDeliveryStatesAreOrderedByTheTrustTheyGive() {
        List<TrustState> trust = Arrays.stream(State.values())
                .map(s -> TrustRules.reasons(facts(s, true, null)).get(0).state()).toList();
        assertThat(trust).isSortedAccordingTo(Comparator.comparingInt(TrustState::severity));
    }

    @Test
    void aMissedReasonCarriesItsStreakZoneAndJudgment() {
        TrustReason reason = TrustRules.reasons(facts(State.MISSED, true, null)).get(0);
        assertThat(reason.since()).isEqualTo(STREAK);
        assertThat(reason.zone()).isEqualTo("Europe/Paris");
        assertThat(reason.judgedAt()).isEqualTo(JUDGED);
    }

    @ParameterizedTest
    @CsvSource({"UNCHECKED, delivery.unchecked", "SUSPENDED, delivery.suspended"})
    void aFirstJudgedDeliveryIsNeverHiddenByAMissingAttestation(State delivery, String code) {
        List<TrustReason> reasons = TrustRules.reasons(facts(delivery, false, null));
        assertThat(reasons).extracting(TrustReason::code).containsExactly(code);
    }

    @Test
    void aFirstMissedDeliveryIsLateEvenWithoutAPriorAttestation() {
        List<TrustReason> reasons = TrustRules.reasons(facts(State.MISSED, false, null));
        assertThat(reasons).hasSize(1);
        assertThat(reasons.get(0).state()).isEqualTo(TrustState.LATE);
        assertThat(reasons.get(0).code()).isEqualTo("delivery.missed");
    }

    @Test
    void aFailedLastRunAddsItsReason() {
        List<TrustReason> reasons = TrustRules.reasons(facts(State.MISSED, true, "Failed"));
        assertThat(reasons).extracting(TrustReason::code).containsExactly("run.failed", "delivery.missed");
        assertThat(reasons.get(0).state()).isEqualTo(TrustState.FAILED);
        assertThat(reasons.get(0).since()).isEqualTo(RUN_END);
        assertThat(reasons).extracting(TrustReason::writer).containsOnly(WRITER);
    }

    /**
     * #2432: only a Completed last run attests. A Partial one did not read everything, or is not sure it read it right;
     * a Cancelled one that ran stopped before the end.
     */
    @ParameterizedTest
    @CsvSource({"Partial, run.partial", "Cancelled, run.cancelled"})
    void aLastRunThatDidNotReadEverythingIsNeverAttested(String status, String code) {
        List<TrustReason> reasons = TrustRules.reasons(facts(State.HEALTHY, true, status));
        assertThat(reasons).extracting(TrustReason::code).containsExactly(code, "delivery.healthy");
        assertThat(reasons.get(0).state()).isEqualTo(TrustState.UNKNOWN);
        assertThat(reasons.get(0).since()).as("when it ended").isEqualTo(RUN_END);
        assertThat(TrustRules.state(reasons, 1)).isEqualTo(TrustState.UNKNOWN);
    }

    @Test
    void aPartialLastRunNeverHidesALateDelivery() {
        List<TrustReason> reasons = TrustRules.reasons(facts(State.MISSED, true, "Partial"));
        assertThat(reasons).extracting(TrustReason::code).containsExactly("run.partial", "delivery.missed");
        assertThat(TrustRules.state(reasons, 1)).isEqualTo(TrustState.LATE);
    }

    /**
     * #2441: rows the stream lost and nobody replayed or discarded are missing from what was computed, whatever its
     * last run says: unknown, never attested, with its reason before the delivery's.
     */
    @Test
    void aStreamWithRowsLostIsNeverAttested() {
        List<TrustReason> reasons = TrustRules.reasons(facts(State.HEALTHY, true, "Completed", true));
        assertThat(reasons).extracting(TrustReason::code).containsExactly("content.rows-lost", "delivery.healthy");
        assertThat(reasons.get(0).state()).isEqualTo(TrustState.UNKNOWN);
        assertThat(reasons.get(0).component()).isEqualTo("endpoint:c/e");
        assertThat(reasons.get(0).writer()).isEqualTo(WRITER);
        assertThat(TrustRules.state(reasons, 1)).isEqualTo(TrustState.UNKNOWN);
    }

    @Test
    void rowsLostNeverHideAFailedRunNorALateDelivery() {
        List<TrustReason> reasons = TrustRules.reasons(facts(State.MISSED, true, "Failed", true));
        assertThat(reasons).extracting(TrustReason::code)
                .containsExactly("run.failed", "content.rows-lost", "delivery.missed");
        assertThat(TrustRules.state(reasons, 1)).isEqualTo(TrustState.FAILED);
        assertThat(TrustRules.state(TrustRules.reasons(facts(State.MISSED, true, "Completed", true)), 1))
                .isEqualTo(TrustState.LATE);
    }

    private static TrustReason reason(TrustState state) {
        return new TrustReason("x", state, "endpoint:c/e", null, null, null, null, List.of());
    }

    @Test
    void stateIsTheWorst() {
        assertThat(TrustRules.state(List.of(reason(TrustState.ATTESTED), reason(TrustState.UNWATCHED),
                reason(TrustState.LATE)), 3)).isEqualTo(TrustState.LATE);
        assertThat(TrustRules.state(List.of(reason(TrustState.UNKNOWN), reason(TrustState.FAILED)), 2))
                .isEqualTo(TrustState.FAILED);
    }

    @Test
    void attestedNeedsAStream() {
        assertThat(TrustRules.state(List.of(), 0)).isEqualTo(TrustState.UNKNOWN);
        assertThat(TrustRules.state(List.of(reason(TrustState.ATTESTED)), 1)).isEqualTo(TrustState.ATTESTED);
    }

    @Test
    void confirmedNeedsAKnownAnswerOnAttestedData() {
        assertThat(TrustRules.confirmed(BusinessState.HEALTHY, TrustState.LATE)).isFalse();
        assertThat(TrustRules.confirmed(BusinessState.CRITICAL, TrustState.ATTESTED)).isTrue();
        assertThat(TrustRules.confirmed(BusinessState.UNKNOWN, TrustState.ATTESTED)).isFalse();
    }
}

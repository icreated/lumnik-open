package io.lumnik.hub.process;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2287: a row Process's subject, stored structured so a sweep can read its row back. */
class RowSubjectTest {

    @Test
    void anEntitySubjectGivesItsMatchValuesBack() {
        RowSubject s = RowSubject.ofMatch(List.of("O-2", "2026-12-04"));
        assertThat(s.fusedKey()).map(FusedRowReader.FusedKey::values).contains(List.of("O-2", "2026-12-04"));
        assertThat(s.rowId()).isEmpty();
        assertThat(s.json()).isEqualTo("{\"match\":[\"O-2\",\"2026-12-04\"]}");
    }

    @Test
    void aRowSubjectGivesItsIdBack() {
        RowSubject s = RowSubject.ofRow(9_007_199_254_740_993L);   // past 2^53: kept exact, as text
        assertThat(s.rowId()).hasValue(9_007_199_254_740_993L);
        assertThat(s.fusedKey()).isEmpty();
        assertThat(s.json()).isEqualTo("{\"id\":\"9007199254740993\"}");
    }

    @Test
    void theDigestIsStableAndBounded() {
        String d = RowSubject.ofMatch(List.of("O-2")).digest();
        assertThat(d).isEqualTo(RowSubject.ofMatch(List.of("O-2")).digest()).hasSize(64).matches("[0-9a-f]+");
    }

    @Test
    void anIdAndAMatchNeverCollide() {
        assertThat(RowSubject.ofRow(7).digest()).isNotEqualTo(RowSubject.ofMatch(List.of("7")).digest());
    }

    @Test
    void theOrderOfTheMatchValuesIsTheIdentity() {
        assertThat(RowSubject.ofMatch(List.of("a", "b")).digest()).isNotEqualTo(RowSubject.ofMatch(List.of("b", "a")).digest());
    }

    @Test
    void aStoredSubjectReadsBackAsItWasWritten() {
        RowSubject s = RowSubject.ofMatch(List.of("O-2", "x\"y"));
        assertThat(RowSubject.parse(s.json())).isEqualTo(s);
        assertThat(RowSubject.parse(RowSubject.ofRow(5).json())).isEqualTo(RowSubject.ofRow(5));
    }

    @Test
    void aMatchWithoutAValueIsRefused() {
        assertThatThrownBy(() -> RowSubject.ofMatch(Arrays.asList("O-2", null))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RowSubject.ofMatch(List.of())).isInstanceOf(IllegalArgumentException.class);
    }
}

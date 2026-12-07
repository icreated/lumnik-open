package io.lumnik.hub.process.watch;

import io.lumnik.hub.view.ViewFilter;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** #2287: one way to write a condition, shared by the metric watch's fingerprint and the row watch's. */
class ConditionTextTest {

    private static String written(String raw, boolean numberColumn) {
        return ConditionText.written(ViewFilter.parseProcessCondition(raw), numberColumn);
    }

    @Test
    void aNumberComparedByValueIsWrittenByItsValue() {
        assertThat(written("amount>15.0", false)).isEqualTo(written("amount>15", false)).isEqualTo("amount > 15");
        assertThat(written("amount=15.0", true)).isEqualTo(written("amount=15", true));
    }

    @Test
    void anEqualityOnTextKeepsTheTextAsWritten() {
        assertThat(written("code=01", false)).isEqualTo("code = 01");
        assertThat(written("code=15.0", false)).isNotEqualTo(written("code=15", false));
    }

    @Test
    void aColumnOperandIsWrittenInBraces() {
        assertThat(written("measured_at>{calib_valid_until}", false)).isEqualTo("measured_at > {calib_valid_until}");
    }
}

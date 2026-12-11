package io.lumnik.hub.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.junit.jupiter.api.Test;

class RowAnchorTest {

    @Test
    void aCorruptStoredAnchorsKeepsTheJacksonFailureAsItsCause() {
        assertThatThrownBy(() -> RowAnchor.parse("[{not json"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("a row watch's anchors are not JSON")
            .hasCauseInstanceOf(JsonProcessingException.class);
    }

    @Test
    void noStoredAnchorsReadAsNone() {
        assertThat(RowAnchor.parse(null)).isEmpty();
    }
}

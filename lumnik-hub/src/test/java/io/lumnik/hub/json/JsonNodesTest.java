package io.lumnik.hub.json;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JsonNodesTest {

    /** #2658: a decoded JSON value is named by its JSON type with its article, never by its Java class. */
    @Test void typeOf_namesTheJsonTypeNeverTheJavaClass() {
        assertThat(JsonNodes.typeOf("x")).isEqualTo("a string");
        assertThat(JsonNodes.typeOf(42)).isEqualTo("a number");
        assertThat(JsonNodes.typeOf(new BigDecimal("4.2"))).isEqualTo("a number");
        assertThat(JsonNodes.typeOf(true)).isEqualTo("a boolean");
        assertThat(JsonNodes.typeOf(List.of())).isEqualTo("a list");
        assertThat(JsonNodes.typeOf(Map.of())).isEqualTo("an object");
        assertThat(JsonNodes.typeOf(null)).isEqualTo("null");
        assertThat(JsonNodes.typeOf(new Object())).isEqualTo("a value of another kind");
    }

    private final ObjectMapper m = new ObjectMapper();

    @Test void nonBlank_trueOnlyForNonBlankText() {
        ObjectNode n = m.createObjectNode();
        n.put("s", "x"); n.put("blank", "   "); n.putNull("nul"); n.put("num", 5);
        assertThat(JsonNodes.nonBlank(n.get("s"))).isTrue();
        assertThat(JsonNodes.nonBlank(n.get("blank"))).isFalse();
        assertThat(JsonNodes.nonBlank(n.get("nul"))).isFalse();
        assertThat(JsonNodes.nonBlank(n.get("num"))).isFalse();
        assertThat(JsonNodes.nonBlank(n.get("missing"))).isFalse();
        assertThat(JsonNodes.nonBlank(n.path("missing"))).isFalse();
    }

    @Test void blankOrNull_trueForMissingNullOrBlankText() {
        ObjectNode n = m.createObjectNode();
        n.put("s", "x"); n.put("blank", "   "); n.putNull("nul");
        assertThat(JsonNodes.blankOrNull(n.path("s"))).isFalse();
        assertThat(JsonNodes.blankOrNull(n.path("blank"))).isTrue();
        assertThat(JsonNodes.blankOrNull(n.path("nul"))).isTrue();
        assertThat(JsonNodes.blankOrNull(n.path("missing"))).isTrue();
    }

    @Test void blankOrNull_handlesNullReference() {
        // node.get("missing") returns a literal null (not MissingNode); the helper must not NPE.
        assertThat(JsonNodes.blankOrNull(null)).isTrue();
        assertThat(JsonNodes.blankOrNull(m.createObjectNode().get("missing"))).isTrue();
    }

    @Test void textOrNull_textOnlyWhenRealAndNonBlank() {
        ObjectNode n = m.createObjectNode();
        n.put("s", "x"); n.put("blank", "   "); n.putNull("nul"); n.put("num", 5);
        assertThat(JsonNodes.textOrNull(n.path("s"))).isEqualTo("x");
        assertThat(JsonNodes.textOrNull(n.path("blank"))).isNull();
        assertThat(JsonNodes.textOrNull(n.path("nul"))).isNull();
        assertThat(JsonNodes.textOrNull(n.path("num"))).isNull();
        assertThat(JsonNodes.textOrNull(n.path("missing"))).isNull();
    }

    @Test void textOrNull_handlesNullReference() {
        // Same contract as its siblings: a literal null (node.get() on an absent field) is an
        // absent optional field, not an NPE.
        assertThat(JsonNodes.textOrNull(null)).isNull();
        assertThat(JsonNodes.textOrNull(m.createObjectNode().get("missing"))).isNull();
    }

    @Test void read_givesTheTreeOfAText() throws Exception {
        assertThat(JsonNodes.read("{\"a\": [1, 2]}").path("a")).hasSize(2);
    }

    @Test void read_keepsTheJacksonFailureOfACorruptText() {
        assertThatThrownBy(() -> JsonNodes.read("{not json")).isInstanceOf(JsonProcessingException.class);
    }
}

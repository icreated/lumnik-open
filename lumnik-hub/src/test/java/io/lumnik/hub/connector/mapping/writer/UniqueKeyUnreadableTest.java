package io.lumnik.hub.connector.mapping.writer;

import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.Transform;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2683: an item whose unique_key its transform cannot read fails the run in the hub's words — the key's path, the
 * table, the transform and the value's type — never the value (the source's data) nor the JDK's text beneath.
 */
class UniqueKeyUnreadableTest {

    private static HybridJsonbSpec keyed(Transform t) {
        return new HybridJsonbSpec("ext.orders", "$.id", List.of(), Optional.of(t));
    }

    @Test
    void aKeyParseIso8601CannotReadIsSaidByItsTypeNeverItsValue() {
        assertThatThrownBy(() -> HybridJsonbWriter.keyOf("ORD-2026-secret", keyed(Transform.PARSE_ISO8601)))
            .isInstanceOf(AuthoredRunFailure.class)
            .hasMessage("unique_key '$.id' of ext.orders: parse_iso8601 cannot read a string")
            .message().doesNotContain("ORD-2026");
    }

    /** from_epoch on a string: a ClassCastException beneath, whose text names java.lang classes — never the run's. */
    @Test
    void aKeyFromEpochCannotReadNamesNoJavaClass() {
        assertThatThrownBy(() -> HybridJsonbWriter.keyOf("1700000000", keyed(Transform.FROM_EPOCH)))
            .isInstanceOf(AuthoredRunFailure.class)
            .hasMessage("unique_key '$.id' of ext.orders: from_epoch cannot read a string")
            .hasCauseInstanceOf(ClassCastException.class);
    }

    @Test
    void aKeyItsTransformReadsIsTheRowsIdentity() {
        assertThat(HybridJsonbWriter.keyOf("  A-1  ", keyed(Transform.TRIM))).isEqualTo("A-1");
    }
}

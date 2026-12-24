package io.lumnik.hub.audit;

import io.lumnik.common.json.Mappers;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2498: a definition's hash is stored (a run's witness, a carry's mapping fingerprint), so the text it hashes never
 * moves: a date as a number, as {@code Mappers.canonical} writes it. The expected digest is
 * {@code printf '%s' '{"a":[1,"x",null],"b":{"c":true,"d":2},"t":1734170000123}' | shasum -a 256}.
 */
class CanonicalHashTest {

    @Test
    void hashesTheValueAsCompactJsonItsKeysSortedAtEveryDepth() {
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("d", 2);
        inner.put("c", true);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("b", inner);
        value.put("a", Arrays.asList(1, "x", null));
        value.put("t", new Timestamp(1734170000123L));

        assertThat(CanonicalHash.of(value))
            .isEqualTo("a0a2462b0cae2161c86ff2e51ca91bb617ed9171fb25cb12d2f3676bc3dd32b6");
    }
}

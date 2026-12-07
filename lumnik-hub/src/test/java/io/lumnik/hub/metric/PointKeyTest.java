package io.lumnik.hub.metric;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.hub.metric.PointKey.Kind;
import io.lumnik.hub.sql.JoinKeys;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** #2288: a point's key as the point and the joining row both write it — same kind, same canonical text. */
class PointKeyTest {

    @ParameterizedTest
    @CsvSource({"text, VALUE", "numeric, VALUE", "bigint, VALUE", "'numeric(12,2)', VALUE", "date, DATE",
        "timestamp without time zone, INSTANT", "timestamptz, INSTANT", "timestamp(3) with time zone, INSTANT"})
    void aTypeIsOfOneKind(String type, Kind kind) {
        assertThat(PointKey.kind(type)).isEqualTo(kind);
    }

    @Test
    void aMissingTypeIsAText() {
        assertThat(PointKey.kind(null)).isEqualTo(Kind.VALUE);
    }

    @Test
    void eachKindHasItsCanonicalText() {
        assertThat(PointKey.canonical("x", "numeric")).isEqualTo(JoinKeys.normalised("x"));
        assertThat(PointKey.canonical("x", "date")).isEqualTo("to_char(x, 'YYYY-MM-DD')");
        assertThat(PointKey.canonical("x", "timestamp with time zone"))
            .isEqualTo("to_char(x AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US')");
        assertThat(PointKey.canonical("x", "timestamp without time zone"))
            .isEqualTo("to_char(x, 'YYYY-MM-DD\"T\"HH24:MI:SS.US')");
    }

    @Test
    void aKeyWithAnEmptyPartMeetsNothing() {
        assertThat(PointKey.digest(List.of("a", "b")))
            .isEqualTo("(CASE WHEN a IS NULL OR b IS NULL THEN NULL ELSE sha256(convert_to(jsonb_build_array(a, b)::text, "
                + "'UTF8')) END)");
    }
}

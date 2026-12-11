package io.lumnik.hub.metric;

import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * #2342: {@code least} and {@code greatest} are empty when any operand is, as {@code + - * /} are; {@code coalesce}
 * alone reads an empty as a value. PostgreSQL's own functions skip a NULL, so the rule is proved on PostgreSQL, through
 * the one renderer metric formulas, aggregate expressions, Entity formulas (#2300) and periods formulas (#2304) share.
 */
@QuarkusTest
class MetricFormulaEmptyOperandIT {

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @ParameterizedTest(name = "{0} with {1} is {2}")
    @CsvSource(delimiter = '|', nullValues = "EMPTY", value = {
        "greatest(x, 0)            | x=EMPTY                 | EMPTY",
        "greatest(0, x)            | x=EMPTY                 | EMPTY",
        "least(x, 10)              | x=EMPTY                 | EMPTY",
        "least(x, y, 3)            | x=1;y=EMPTY             | EMPTY",
        "greatest(a, b, c, d)      | a=1;b=2;c=3;d=EMPTY     | EMPTY",
        "greatest(least(x, 5), 0)  | x=EMPTY                 | EMPTY",
        "round(greatest(x, 0) * 2) | x=EMPTY                 | EMPTY",
        // no empty operand: PostgreSQL's value, unchanged
        "greatest(x, 0)            | x=-2                    | 0",
        "greatest(x, 0)            | x=5                     | 5",
        "least(x, 10)              | x=3                     | 3",
        "greatest(a, b, c, d)      | a=1;b=7;c=3;d=2         | 7",
        "greatest(least(x, 5), 0)  | x=7                     | 5",
        "-greatest(x, 1) + 2       | x=4                     | -2",
        // coalesce is how a formula reads an empty as a value, and only when written
        "coalesce(x, 0)            | x=EMPTY                 | 0",
        "greatest(coalesce(x, 0), 1) | x=EMPTY               | 1",
    })
    void anEmptyOperandMakesTheResultEmpty(String formula, String operands, String expected) {
        Map<String, String> values = new HashMap<>();
        for (String pair : operands.split(";")) {
            String[] kv = pair.split("=");
            values.put(kv[0], kv[1].equals("EMPTY") ? "NULL" : kv[1]);
        }
        String sql = MetricCompiler.sql(MetricExprParser.parse(formula, true),
            name -> "(" + values.get(name) + ")::numeric");

        Optional<String> read = evaluate("SELECT (" + sql + ")::text");

        if (expected == null) assertThat(read).as(sql).isEmpty();
        else assertThat(read).as(sql).hasValueSatisfying(v -> assertNumber(v, expected));
    }

    @Test
    void anAverageNeverCountsAnUnknownRowAsZero() {
        String expression = MetricCompiler.sql(MetricExprParser.parse("greatest(x, 0)", false));

        Optional<String> read = evaluate("SELECT avg(" + expression + ")::text"
            + " FROM (VALUES (NULL::numeric), (4::numeric)) AS t(x)");

        assertThat(read).hasValueSatisfying(v -> assertNumber(v, "4"));
    }

    private static void assertNumber(String read, String expected) {
        assertThat(new BigDecimal(read)).isEqualByComparingTo(expected);
    }

    private Optional<String> evaluate(String sql) {
        return Jdbc.queryOne(adminDs, "#2342 formula", sql, ps -> { }, rs -> rs.getString(1));
    }
}

package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.SqlLexer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/** #2841: the query of a question that opens a date carries the bounds the question gives, and no other. */
class OpenDateGuardTest {

    private static final String SELECT = "SELECT COUNT(*) FROM connector.t_x WHERE ";

    /** As Ask does: the bounds written the one way first, then judged. */
    private static boolean refused(String question, String where) {
        return OpenDateGuard.check(SqlLexer.tokenize(OpenDateGuard.canonical(SELECT + where, question)), question)
            .isPresent();
    }

    /**
     * A day compared with a timestamp is its midnight: {@code > '2026-02-28'} holds that afternoon, {@code <= '2026-09-30'}
     * leaves it out. The same bound written from the next day is right on a date and on a timestamp.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        depuis mars 2026            | "d" > '2026-02-28'                          | "d" >= '2026-03-01'
        depuis mars 2026            | '2026-02-28' < "d"                          | '2026-03-01' <= "d"
        depuis mars 2026            | x."d" > DATE '2026-02-28' AND "a" > 5       | x."d" >= DATE '2026-03-01' AND "a" > 5
        depuis mars 2026            | "d" > '2026-02-28 23:59:59'                 | "d" >= '2026-03-01'
        depuis mars 2026            | to_char("d", 'YYYY-MM') > '2026-02'         | to_char("d", 'YYYY-MM') >= '2026-03'
        avant octobre 2026          | "d" <= '2026-09-30'                         | "d" < '2026-10-01'
        avant octobre 2026          | '2026-09-30'::date >= "d"                   | '2026-10-01'::date > "d"
        avant octobre 2026          | "d" <= '2026-09-30 23:59:59.999'            | "d" < '2026-10-01'
        pas livré depuis mars 2026  | MAX("d") <= '2026-02-28'                    | MAX("d") < '2026-03-01'
        du 2026-03-01 au 2026-06-30 | "d" BETWEEN '2026-03-01' AND '2026-06-30'   | ("d" >= '2026-03-01' AND "d" < '2026-07-01')
        du 2026-03-01 au 2026-06-30 | "s" = 'x' AND x."d"::date BETWEEN DATE '2026-03-01' AND '2026-06-30'::date OR "a" = 1 | "s" = 'x' AND (x."d"::date >= DATE '2026-03-01' AND x."d"::date < '2026-07-01'::date) OR "a" = 1
        du 2026-03-01 au 2026-06-30 | "d" BETWEEN '2026-03-01' AND '2026-06-30' GROUP BY "a" | ("d" >= '2026-03-01' AND "d" < '2026-07-01') GROUP BY "a"
        du 2026-03-01 au 2026-06-30 | "d" BETWEEN '2026-03-01' AND '2026-06-30' LIMIT 5 | ("d" >= '2026-03-01' AND "d" < '2026-07-01') LIMIT 5
        du 2026-03-01 au 2026-06-30 | (CAST("d" AS date) BETWEEN '2026-03-01' AND '2026-06-30') | ((CAST("d" AS date) >= '2026-03-01' AND CAST("d" AS date) < '2026-07-01'))
        """)
    void aBoundIsWrittenTheOneWayRightOnATimestamp(String question, String where, String expected) {
        assertThat(OpenDateGuard.canonical(SELECT + where, question)).isEqualTo(SELECT + expected);
        assertThat(refused(question, where)).isFalse();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        depuis mars 2026            | "d" >= '2026-03-01'
        depuis mars 2026            | "d" > '2026-03-01'
        depuis mars 2026            | "d" > '2026-02-28' + INTERVAL '1 day'
        depuis mars 2026            | "ref" > 'SO-2026-02-28'
        du 2026-03-01 au 2026-06-30 | "d" NOT BETWEEN '2026-03-01' AND '2026-06-30'
        du 2026-03-01 au 2026-06-30 | "d" AT TIME ZONE 'UTC' BETWEEN '2026-03-01' AND '2026-06-30'
        du 2026-03-01 au 2026-06-30 | "d"::timestamp with time zone BETWEEN '2026-03-01' AND '2026-06-30'
        du 2026-03-01 au 2026-06-30 | "d" BETWEEN '2026-03-01' AND '2026-06-30'::timestamp with time zone
        du 2026-03-01 au 2026-06-30 | "d" BETWEEN '2026-03-01' AND ('2026-06-30')::date
        du 2026-03-01 au 2026-06-30 | "d" BETWEEN '2026-03-01' AND '2026-06-30' AT TIME ZONE 'UTC'
        en mars 2026                | "d" <= '2026-03-31'
        """)
    void anyOtherQueryIsLeftAsWritten(String question, String where) {
        assertThat(OpenDateGuard.canonical(SELECT + where, question)).isEqualTo(SELECT + where);
    }

    @Test
    void noSqlStaysNoSql() {
        assertThat(OpenDateGuard.canonical(null, "depuis mars 2026")).isNull();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        depuis mars 2026          | "d" >= '2026-03-01' AND "d" < '2026-04-01'
        depuis mars 2026          | "d" BETWEEN '2026-03-01' AND '2026-03-31'
        depuis mars 2026          | "d" >= DATE '2026-03-01' AND "d" < DATE '2026-04-01'
        depuis mars 2026          | "d" >= '2026-03-01'::date AND "d" < '2026-03-01'::date + INTERVAL '1 month'
        depuis mars 2026          | date_trunc('month', "d") = '2026-03-01'
        depuis mars 2026          | to_char("d", 'YYYY-MM') = '2026-03'
        depuis mars 2026          | '2026-04-01' > "d"
        depuis mars 2026          | "d" > '2026-03-01'
        depuis mars 2026          | "d" < '2026-03-01'
        depuis mars 2026          | "d" > '2026-02-28 00:00:00'
        depuis mars 2026          | "d" >= '2026-03-01 12:00:00'
        depuis mars 2026          | "d" >= '2026-03-01 00:00:00+01'
        depuis mars 2026          | "d" > '2026-02-28' + INTERVAL '1 day'
        avant octobre 2026        | "d" <= '2026-09-30 00:00:00'
        avant octobre 2026        | "d" < '2026-10-01 08:00'
        du 2026-03-01 au 2026-06-30 | "d" AT TIME ZONE 'UTC' BETWEEN '2026-03-01' AND '2026-06-30'
        après mars 2026           | "d" >= '2026-03-01' AND "d" < '2026-04-01'
        après mars 2026           | "d" >= '2026-03-01'
        avant octobre 2026        | "d" >= '2026-10-01' AND "d" < '2026-11-01'
        avant octobre 2026        | "d" < '2026-11-01'
        jusqu'à juin 2026         | "d" < '2026-06-01'
        since March 2026          | "d" >= '2026-03-01' AND "d" <= '2026-12-31'
        """)
    void anotherBoundIsRefused(String question, String where) {
        assertThat(refused(question, where)).isTrue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        depuis mars 2026                                    | "d" >= '2026-03-01'
        depuis mars 2026                                    | "d" >= '2026-03-01 00:00:00' AND "ref" = 'SO-2026-04-01'
        depuis mars 2026                                    | "d" > '2026-02-28'
        depuis mars 2026                                    | '2026-03-01' <= "d"
        depuis mars 2026                                    | "d" >= '2026-03-01T00:00:00Z'
        depuis mars 2026                                    | "d" >= '2026-03-01 00:00:00 UTC'
        depuis mars 2026                                    | to_char("d", 'YYYY-MM') >= '2026-03'
        depuis mars 2026                                    | EXTRACT(YEAR FROM "d") = 2026
        après mars 2026                                     | "d" >= '2026-04-01'
        après mars 2026                                     | "d" > '2026-03-31'
        avant octobre 2026                                  | "d" < '2026-10-01'
        avant octobre 2026                                  | "d" <= '2026-09-30 23:59:59'
        du 2026-03-01 au 2026-06-30                         | "d" BETWEEN '2026-03-01' AND '2026-06-30'
        du 2026-03-01 au 2026-06-30                         | "d" >= '2026-03-01' AND "d" < '2026-07-01'
        commandées depuis mars 2026 et livrées en juin 2026 | "c" >= '2026-03-01' AND "l" >= '2026-06-01' AND "l" < '2026-07-01'
        commandées depuis mars 2026, livrées le 4 juin 2026 | "c" >= '2026-03-01' AND "l" = '2026-06-04'
        qui n'ont pas commandé depuis mars 2026             | MAX("d") < '2026-03-01'
        en mars 2026                                        | "d" >= '2026-03-01' AND "d" < '2027-01-01'
        """)
    void theBoundsOfTheQuestionPass(String question, String where) {
        assertThat(refused(question, where)).isFalse();
    }

    /** #2841: a bound under a negation is the other one, or one the guard cannot read. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        depuis mars 2026   | NOT ("d" >= '2026-03-01')
        depuis mars 2026   | NOT "d" >= '2026-03-01'
        depuis mars 2026   | "a" > 5 AND NOT (("d" >= '2026-03-01'))
        depuis mars 2026   | NOT ('2026-03-01' <= "d")
        depuis mars 2026   | NOT ("d" > '2026-02-28')
        depuis mars 2026   | NOT ("d" >= '2026-03-01' AND "a" > 5)
        depuis mars 2026   | NOT ("a" > 5 OR ("d" >= '2026-03-01'))
        depuis mars 2026   | ("d" >= '2026-03-01') IS FALSE
        depuis mars 2026   | ("d" >= '2026-03-01') IS NOT TRUE
        depuis mars 2026   | ("d" >= '2026-03-01') = false
        depuis mars 2026   | CASE WHEN "d" >= '2026-03-01' THEN false ELSE true END
        depuis mars 2026   | CASE WHEN "d" >= '2026-03-01' THEN 0 ELSE 1 END = 1
        depuis mars 2026   | NOT EXISTS (SELECT 1 FROM o WHERE o."c" = "id" AND o."d" >= '2026-03-01')
        depuis mars 2026   | "id" NOT IN (SELECT "c" FROM o WHERE "d" >= '2026-03-01')
        depuis mars 2026   | true EXCEPT SELECT 1 FROM o WHERE "d" >= '2026-03-01'
        les commandes non livrées depuis mars 2026 | NOT ("d" >= '2026-03-01')
        les commandes non livrées depuis mars 2026 | "d" < '2026-03-01'
        avant octobre 2026 | NOT ("d" < '2026-10-01')
        avant octobre 2026 | NOT ("d" >= '2026-10-01' AND "a" > 5)
        du 2026-03-01 au 2026-06-30 | NOT ("d" BETWEEN '2026-03-01' AND '2026-06-30')
        du 2026-03-01 au 2026-06-30 | NOT "d" BETWEEN '2026-03-01' AND '2026-06-30'
        du 2026-03-01 au 2026-06-30 | "d" NOT BETWEEN '2026-03-01' AND '2026-06-30'
        """)
    void aNegatedBoundIsRefused(String question, String where) {
        assertThat(refused(question, where)).isTrue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        depuis mars 2026   | NOT ("d" < '2026-03-01')
        depuis mars 2026   | NOT NOT ("d" >= '2026-03-01')
        depuis mars 2026   | NOT "closed" AND "d" >= '2026-03-01'
        depuis mars 2026   | "d" >= '2026-03-01' AND NOT "closed"
        depuis mars 2026   | NOT ("s" = 'x' OR "a" > 5) AND ("d" >= '2026-03-01')
        depuis mars 2026   | "id" NOT IN (1, 2) AND "d" >= '2026-03-01'
        depuis mars 2026   | "s" IS NOT NULL AND "d" >= '2026-03-01'
        depuis mars 2026   | ("d" >= '2026-03-01') IS TRUE
        depuis mars 2026   | EXISTS (SELECT 1 FROM o WHERE o."c" = "id" AND o."d" >= '2026-03-01')
        depuis mars 2026   | "id" IN (SELECT "c" FROM o WHERE "d" >= '2026-03-01')
        depuis mars 2026   | true GROUP BY "c" HAVING SUM(CASE WHEN "d" >= '2026-03-01' THEN 1 ELSE 0 END) > 3
        avant octobre 2026 | NOT ("d" >= '2026-10-01')
        avant octobre 2026 | NOT ("d" > '2026-09-30')
        qui n'ont pas commandé depuis mars 2026 | NOT EXISTS (SELECT 1 FROM o WHERE o."c" = "id" AND o."d" >= '2026-03-01')
        qui n'ont pas commandé depuis mars 2026 | "id" NOT IN (SELECT "c" FROM o WHERE "d" >= '2026-03-01')
        qui n'ont pas commandé depuis mars 2026 | NOT (MAX("d") >= '2026-03-01')
        les commandes non livrées depuis mars 2026 | "d" >= '2026-03-01' AND "id" NOT IN (SELECT "o" FROM l)
        les commandes non livrées depuis mars 2026 | NOT EXISTS (SELECT 1 FROM l WHERE l."o" = "id" AND l."d" >= '2026-03-01')
        tous les clients sauf ceux qui ont commandé depuis mars 2026 | "id" NOT IN (SELECT "c" FROM o WHERE "d" >= '2026-03-01')
        customers excluding those who ordered since March 2026 | true EXCEPT SELECT 1 FROM o WHERE "d" >= '2026-03-01'
        quels clients n'ont pas commandé du 2026-03-01 au 2026-06-30 | NOT EXISTS (SELECT 1 FROM o WHERE "d" BETWEEN '2026-03-01' AND '2026-06-30')
        du 2026-03-01 au 2026-06-30 | NOT "closed" AND "d" BETWEEN '2026-03-01' AND '2026-06-30'
        """)
    void aBoundThatNoNegationTouchesPasses(String question, String where) {
        assertThat(refused(question, where)).isFalse();
    }

    @Test
    void theRefusalSaysWhatTheQuestionOpensAndHowToCloseIt() {
        var refusal = OpenDateGuard.check(SqlLexer.tokenize("SELECT 1 FROM connector.t WHERE d < '2026-04-01'"),
            "Combien de commandes depuis mars 2026 ?").orElseThrow();
        assertThat(refusal.message("fr")).contains("« depuis mars 2026 »", "« du 2026-03-01 au [date] »");
        assertThat(refusal.message("en")).contains("'depuis mars 2026'", "'from 2026-03-01 to [date]'");
        var before = OpenDateGuard.check(SqlLexer.tokenize("SELECT 1 FROM connector.t WHERE d < '2026-11-01'"),
            "avant octobre 2026").orElseThrow();
        assertThat(before.message("fr")).contains("« du [date] au 2026-09-30 »");
    }
}

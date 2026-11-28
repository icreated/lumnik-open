package io.lumnik.hub.sql;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SqlIdentifiersQuoteLiteralTest {

    @Test
    void doublesQuotes() {
        assertThat(SqlIdentifiers.quoteLiteral("O'Hara")).isEqualTo("'O''Hara'");
    }

    @Test
    void keepsBackslashes() {
        // standard_conforming_strings is on: a backslash is an ordinary character
        assertThat(SqlIdentifiers.quoteLiteral("a\\b")).isEqualTo("'a\\b'");
    }

    @Test
    void emptyIsTwoQuotes() {
        assertThat(SqlIdentifiers.quoteLiteral("")).isEqualTo("''");
    }

    @Test
    void severalQuotesInARow() {
        assertThat(SqlIdentifiers.quoteLiteral("a''b")).isEqualTo("'a''''b'");
    }
}

package io.lumnik.hub.connector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/** #2276: a file name is literal but for the glob's {@code *} and {@code ?}, whatever character it holds. */
class GlobsTest {

    @ParameterizedTest(name = "{0} matches {1}: {2}")
    @CsvSource(delimiter = ';', value = {
        "open-items(eu)+.csv;open-items(eu)+.csv;true",
        "open-items(eu)+.csv;open-itemseu.csv;false",
        "a[1].csv;a[1].csv;true",
        "a[1].csv;a1.csv;false",
        "x{2}^$|y.csv;x{2}^$|y.csv;true",
        "back\\slash.csv;back\\slash.csv;true",
        "a.csv;abcsv;false",
        "*.csv;anything.csv;true",
        "*.csv;anything.txt;false",
        "file-?.csv;file-7.csv;true",
        "(*)+.csv;(eu)+.csv;true",
        "(*)+.csv;eu+.csv;false"})
    void a_name_is_literal_but_for_star_and_question_mark(String glob, String name, boolean matches) {
        assertThat(Globs.toPattern(glob).matcher(name).matches()).isEqualTo(matches);
    }

    /** #2276 code review: a supplementary character stays one code point, and * and ? cross a line terminator. */
    @Test
    void a_name_matches_itself_whatever_it_holds() {
        String cjk = "t\uD840\uDC0Bx.csv";
        assertThat(Globs.toPattern(cjk).matcher(cjk).matches()).isTrue();
        assertThat(Globs.toPattern("*-" + cjk).matcher("a-" + cjk).matches()).isTrue();
        assertThat(Globs.toPattern("*.csv").matcher("report\r.csv").matches()).isTrue();
        assertThat(Globs.toPattern("a?b").matcher("a\nb").matches()).isTrue();
    }
}

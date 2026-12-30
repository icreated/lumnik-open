package io.lumnik.hub.export.format;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The four formatters #1090 ships: what each writes, what it refuses at apply, what fails a run. */
class ColumnFormattersTest {

    private static final ObjectMapper YAML = new YAMLMapper();

    static JsonNode params(String flowYaml) {
        try {
            return YAML.readTree(flowYaml);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Nested
    class Lookup {
        private final ColumnFormatterFactory factory = new LookupFormatterFactory();

        @ParameterizedTest(name = "{0} with {1} → {2}")
        @CsvSource(delimiter = '|', textBlock = """
            ACTIVE | '{table: {ACTIVE: A, CLOSED: C}}'                        | A
            OTHER  | '{table: {ACTIVE: A}}'                                   | OTHER
            OTHER  | '{table: {ACTIVE: A}, on-missing: keep}'                 | OTHER
            OTHER  | '{table: {ACTIVE: A}, on-missing: "?"}'                  | ?
            active | '{table: {ACTIVE: A}, on-missing: UNKNOWN}'              | UNKNOWN
            """)
        void translates_through_the_table(String in, String params, String out) {
            assertThat(factory.compile(params(params)).format(in)).isEqualTo(out);
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource(delimiter = '|', textBlock = """
            no table                    | '{}'                                           | table is required
            a list for a table          | '{table: [A, B]}'                              | table must be a mapping
            an empty table              | '{table: {}}'                                  | table must not be empty
            a number as a value         | '{table: {Y: 1}}'                              | table.Y must be text (quote it)
            on-missing null             | '{table: {Y: A}, on-missing: null}'            | on-missing: null is not offered
            on-missing empty            | '{table: {Y: A}, on-missing: ""}'              | on-missing: an empty literal is not offered
            an unknown parameter        | '{table: {Y: A}, default: X}'                  | unknown parameter 'default'
            """)
        void refuses_at_apply(String why, String params, String message) {
            assertThatThrownBy(() -> factory.compile(params(params)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
        }

        @Test
        void on_missing_error_fails_the_run_without_the_value() {
            ColumnFormatter f = factory.compile(params("{table: {ACTIVE: A}, on-missing: error}"));
            assertThatThrownBy(() -> f.format("SECRET-VALUE"))
                .isInstanceOf(ColumnFormatException.class)
                .hasMessageContaining("no entry in table")
                .hasMessageNotContaining("SECRET-VALUE");
        }
    }

    @Nested
    class FormatDate {
        private final ColumnFormatterFactory factory = new FormatDateFormatterFactory();

        @ParameterizedTest(name = "{0} with {1} → {2}")
        @CsvSource(delimiter = '|', textBlock = """
            2019-12-31                       | '{pattern: dd/MM/yyyy}'                          | 31/12/2019
            2004-10-18 23:42:39+00           | '{pattern: dd/MM/yyyy HH:mm}'                    | 18/10/2004 23:42
            2004-10-18 23:42:39+00           | '{pattern: dd/MM/yyyy HH:mm, zone: Europe/Paris}'| 19/10/2004 01:42
            2026-09-06 18:10:17.899174+05:30 | '{pattern: yyyy-MM-dd HH:mm:ss}'                 | 2026-09-06 12:40:17
            2026-08-01T14:30:00+02:00        | '{pattern: yyyyMMddHHmmss}'                      | 20260801123000
            2026-08-01T14:30:00Z             | '{pattern: yyyyMMdd}'                            | 20260801
            2026-08-01 14:30:00              | '{pattern: HH:mm, zone: Europe/Paris}'           | 14:30
            2019-12-31                       | '{pattern: dd MMM yyyy}'                         | 31 Dec 2019
            ' 2019-12-31 '                   | '{pattern: dd/MM/yyyy}'                          | 31/12/2019
            1900-01-01 00:00:00+00:09:21     | '{pattern: yyyy-MM-dd HH:mm:ss}'                 | 1899-12-31 23:50:39
            2026-08-01 14:30:00              | '{pattern: "dd/MM/yyyy hh:mm a"}'                | 01/08/2026 02:30 PM
            2026-12-28                       | '{pattern: yyyyDDD}'                             | 2026362
            """)
        void writes_the_partner_shape(String in, String params, String out) {
            assertThat(factory.compile(params(params)).format(in)).isEqualTo(out);
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource(delimiter = '|', textBlock = """
            no pattern            | '{}'                                   | pattern is required
            a broken pattern      | '{pattern: "dd/MM/yyyy {"}'            | pattern:
            an unknown zone       | '{pattern: dd/MM/yyyy, zone: Mars/X}'  | zone:
            an unknown parameter  | '{pattern: dd/MM/yyyy, locale: fr}'    | unknown parameter 'locale'
            the year of the week  | '{pattern: dd/MM/YYYY}'                | write yyyy
            the day of the year   | '{pattern: DD/MM/yyyy}'                | write dd
            both, as Excel writes | '{pattern: DD/MM/YYYY}'                | write yyyy
            an hour on twelve     | '{pattern: "dd/MM/yyyy hh:mm"}'        | write HH, or add a
            the other one         | '{pattern: "dd/MM/yyyy KK:mm"}'        | write HH, or add a
            midnight as 24        | '{pattern: "dd/MM/yyyy kk:mm"}'        | write HH
            minutes for the month | '{pattern: dd/mm/yyyy}'                | write MM for the month
            with a time after it  | '{pattern: "dd/mm/yyyy HH:mm"}'        | write MM for the month
            minutes alone         | '{pattern: mm}'                        | write MM for the month
            the month for minutes | '{pattern: "dd/MM/yyyy HH:MM"}'        | write mm for the minutes
            alone                 | '{pattern: "HH:MM"}'                   | write mm for the minutes
            with a dot            | '{pattern: "dd/MM/yyyy HH.MM"}'        | write mm for the minutes
            with nothing between  | '{pattern: yyyyMMddHHMM}'              | write mm for the minutes
            with seconds          | '{pattern: yyyyMMddHHMMss}'            | write mm for the minutes
            with a space          | '{pattern: "dd/MM/yyyy HH MM"}'        | write mm for the minutes
            with a dash           | '{pattern: "yyyy-MM-dd HH-MM"}'        | write mm for the minutes
            alone, with a dash    | '{pattern: "HH-MM"}'                   | write mm for the minutes
            alone, with a space   | '{pattern: "HH MM"}'                   | write mm for the minutes
            the time first        | '{pattern: "HH-MM dd/MM/yyyy"}'        | write mm for the minutes
            the time first, dots  | '{pattern: "HH.MM dd.MM.yyyy"}'        | write mm for the minutes
            swapped, a dash       | '{pattern: "dd/mm/yyyy HH-MM"}'        | write mm for the minutes
            swapped, a space      | '{pattern: "dd/mm/yyyy HH MM"}'        | write mm for the minutes
            swapped, ISO          | '{pattern: "yyyy-mm-dd HH-MM"}'        | write mm for the minutes
            swapped, time first   | '{pattern: "HH.MM dd/mm/yyyy"}'        | write mm for the minutes
            the date twice        | '{pattern: "EEEE dd MMMM yyyy (dd/mm/yyyy)"}' | write MM for the month
            after a whole time    | '{pattern: "HH:mm mm/dd/yyyy"}'        | write MM for the month
            and a short date      | '{pattern: "HH:mm mm/yyyy"}'           | write MM for the month
            after an hour alone   | '{pattern: "HH mm/dd/yyyy"}'           | write MM for the month
            the month twice       | '{pattern: "dd/mm/yyyy (MMM)"}'       | write MM for the month
            with nothing between  | '{pattern: "ddmmyyyy MMM"}'           | write MM for the month
            the day twice         | '{pattern: "EEEE dd MMMM yyyy (DD/MM/yyyy)"}' | write dd
            the day twice, packed | '{pattern: "dd MMM yyyyMMDD"}'         | write dd
            both swapped          | '{pattern: "dd/mm/yyyy HH:MM"}'        | write mm for the minutes
            minutes, month first  | '{pattern: "mm/dd/yyyy HH:mm"}'        | write MM for the month
            minutes, month last   | '{pattern: "yyyy-dd-mm HH:mm"}'        | write MM for the month
            """)
        void refuses_at_apply(String why, String params, String message) {
            assertThatThrownBy(() -> factory.compile(params(params)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
        }

        /** A letter between quotes is text: it neither excuses the hour on twelve nor is refused. */
        @Test
        void the_word_of_the_hour_hides_no_month() {
            for (String pattern : List.of("dd/MM/yyyy HH'h'MM", "dd/MM/yyyy HH':'MM", "dd/MM/yyyy HH 'h' MM", "HH'h'MM",
                    "dd/MM/yyyy HH 'heures' MM", "dd/MM/yyyy HH'hrs'MM", "dd/MM/yyyy HH 'Uhr' MM", "HH 'Uhr' MM"))
                assertThatThrownBy(() -> factory.compile(params("{pattern: \"" + pattern + "\"}"))).as(pattern)
                    .hasMessageContaining("write mm for the minutes");
        }

        /** An unusual order is not a mistaken letter: what the letter writes is what the pattern says. */
        @ParameterizedTest
        @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            yyyy-dd HH 'in month' MM      | 2026-01 14 in month 08
            HH MM/dd/yyyy                 | 14 08/01/2026
            HH - MM/dd/yyyy               | 14 - 08/01/2026
            HH'h' - MM/yyyy               | 14h - 08/2026
            HH'h' MM/dd/yyyy              | 14h 08/01/2026
            HH'h' MM/yyyy                 | 14h 08/2026
            ss:mm:HH MM/dd/yyyy           | 05:30:14 08/01/2026
            HH MMM yyyy                   | 14 Aug 2026
            yyyy-MM-dd mm 'past' HH       | 2026-08-01 30 past 14
            ss:mm:HH dd/MM/yyyy           | 05:30:14 01/08/2026
            yyyy-MM-dd (DDD)              | 2026-08-01 (213)
            dd/MM DDD                     | 01/08 213
            HHmm-ddMM                     | 1430-0108
            HH.mm-dd.MM.yyyy              | 14.30-01.08.2026
            HH:mm dd/MM/yyyy              | 14:30 01/08/2026
            yyyyMMdd-HHmmss               | 20260801-143005
            yyyy-MM-dd'T'HH:mm:ss         | 2026-08-01T14:30:05
            yyMMddHHmm                    | 2608011430
            dd/MM/yyyy mm:ss              | 01/08/2026 30:05
            yyyy-MM-dd-mm:ss              | 2026-08-01-30:05
            yyyyDDD-mm:ss                 | 2026213-30:05
            mm:ss                         | 30:05
            HHmm-dd (MMM)                 | 1430-01 (Aug)
            """)
        void a_valid_pattern_is_kept(String pattern, String out) {
            assertThat(factory.compile(params("{pattern: \"" + pattern + "\"}")).format("2026-08-01 14:30:05"))
                .isEqualTo(out);
        }

        private static final List<String> DATES = List.of("yyyy-MM-dd", "dd/MM/yyyy", "MM/dd/yyyy", "dd.MM.yyyy", "yyyyMMdd",
            "ddMMyy", "dd MM yyyy", "dd MMM yyyy", "yyyyDDD");
        private static final List<String> TIMES = List.of("HH:mm", "HH:mm:ss", "HHmm", "HHmmss", "HH.mm", "HH-mm", "HH mm",
            "HH'h'mm", "hh:mm a", "mm:ss", "HH");
        private static final List<String> BETWEEN = List.of("", " ", "-", "_", "/", ".", " - ", ", ", "'T'", " 'at' ");

        /** Every usual date beside every usual time, in both orders: kept as written, refused with one letter mistaken. */
        @Test
        void a_date_beside_a_time_is_kept_and_its_typo_refused() {
            List<String> wronglyRefused = new ArrayList<>();
            List<String> wronglyKept = new ArrayList<>();
            for (String date : DATES)
                for (String time : TIMES)
                    for (String between : BETWEEN) {
                        both(date, between, time).filter(this::refused).forEach(wronglyRefused::add);
                        String swapped = date.replaceAll("(?<!M)MM(?!M)", "mm");   // in figures: MMM is no typo of mm
                        Stream.of(both(swapped, between, time).filter(p -> !swapped.equals(date)),
                                both(date.replaceAll("(?<!d)dd", "DD"), between, time).filter(p -> date.contains("dd")),
                                both(date.replace("yy", "YY"), between, time),
                                both(date, between, time.replace("mm", "MM")).filter(p -> time.matches("[Hh].*mm.*")))
                            .flatMap(p -> p).filter(p -> !refused(p)).forEach(wronglyKept::add);
                    }
            assertThat(wronglyRefused).as("valid, and refused").isEmpty();
            assertThat(wronglyKept).as("mistaken, and kept").isEmpty();
        }

        private static Stream<String> both(String date, String between, String time) {
            // glued on one letter, the two would read as one: HHmm then mm/dd
            return Stream.of(date + between + time, time + between + date)
                .filter(p -> !p.matches(".*(m{3}|M{4}|H{3}|d{3}).*"));
        }

        private boolean refused(String pattern) {
            try {
                factory.compile(params("{pattern: \"" + pattern + "\"}"));
                return false;
            } catch (IllegalArgumentException e) {
                return true;
            }
        }

        @Test
        void quoted_letters_are_text() {
            assertThat(factory.compile(params("{pattern: \"'Year' yyyy\"}")).format("2026-12-28")).isEqualTo("Year 2026");
            assertThat(factory.compile(params("{pattern: \"dd MMM yyyy 'Day' HH:mm\"}")).format("2026-12-28 14:30:00"))
                .isEqualTo("28 Dec 2026 Day 14:30");
            assertThatThrownBy(() -> factory.compile(params("{pattern: \"dd/MM/yyyy hh:mm 'at'\"}")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("write HH, or add a");
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource(delimiter = '|', textBlock = """
            not a date                     | 31/12/2019 | '{pattern: dd/MM/yyyy}' | not a date or a timestamp
            a day the month does not have  | 2019-02-30 | '{pattern: dd/MM/yyyy}' | not a date or a timestamp
            an hour past the day           | 2019-02-28 24:00:00 | '{pattern: dd/MM/yyyy}' | not a date or a timestamp
            a time pattern over a date     | 2019-12-31 | '{pattern: HH:mm}'      | the pattern needs a field the value does not carry
            a zone pattern over a date     | 2019-12-31 | '{pattern: dd/MM/yyyy VV}' | the pattern needs a field the value does not carry
            """)
        void a_value_it_cannot_write_fails_the_run_without_the_value(
                String why, String in, String params, String message) {
            ColumnFormatter f = factory.compile(params(params));
            assertThatThrownBy(() -> f.format(in))
                .isInstanceOf(ColumnFormatException.class)
                .hasMessageContaining(message)
                .hasMessageNotContaining(in);
        }
    }

    @Nested
    class FormatNumber {
        private final ColumnFormatterFactory factory = new FormatNumberFormatterFactory();

        @ParameterizedTest(name = "{0} with {1} → {2}")
        @CsvSource(delimiter = '|', textBlock = """
            1234.5600  | '{}'                                    | 1234.5600
            1234.5600  | '{decimal-separator: ","}'              | 1234,5600
            1234.5650  | '{decimal-separator: ",", scale: 2}'    | 1234,57
            -1234.5    | '{scale: 0}'                            | -1235
            1E+3       | '{}'                                    | 1000
            42         | '{scale: 2}'                            | 42.00
            """)
        void writes_plain_digits(String in, String params, String out) {
            assertThat(factory.compile(params(params)).format(in)).isEqualTo(out);
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource(delimiter = '|', textBlock = """
            a separator that is neither  | '{decimal-separator: ";"}' | decimal-separator must be "." or ","
            a negative scale             | '{scale: -1}'              | scale must be an integer from 0 to 18
            a text scale                 | '{scale: two}'             | scale must be an integer from 0 to 18
            an unknown parameter         | '{grouping: true}'         | unknown parameter 'grouping'
            """)
        void refuses_at_apply(String why, String params, String message) {
            assertThatThrownBy(() -> factory.compile(params(params)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
        }

        /** A source value's exponent must not decide how many digits the hub writes: 1E+999999999
         *  in plain digits is a gigabyte string. Refused before toPlainString() builds it. */
        @ParameterizedTest(name = "{0}")
        @CsvSource({"1E+999999999", "1E-999999999", "1E+1000", "1E-1001"})
        void a_number_too_large_for_plain_digits_fails_the_run_without_building_it(String in) {
            ColumnFormatter f = factory.compile(params("{}"));
            assertThatThrownBy(() -> f.format(in))
                .isInstanceOf(ColumnFormatException.class)
                .hasMessageContaining("too large to write as plain digits")
                .hasMessageNotContaining(in);
        }

        @Test
        void the_largest_plain_number_still_writes() {
            assertThat(factory.compile(params("{}")).format("1E+999")).hasSize(1000);
        }

        @Test
        void a_value_that_is_not_a_number_fails_the_run_without_the_value() {
            ColumnFormatter f = factory.compile(params("{}"));
            assertThatThrownBy(() -> f.format("12abc"))
                .isInstanceOf(ColumnFormatException.class)
                .hasMessageContaining("not a decimal number")
                .hasMessageNotContaining("12abc");
        }
    }

    @Nested
    class Mask {
        private final ColumnFormatterFactory factory = new MaskFormatterFactory();

        @ParameterizedTest(name = "{0} with {1} → {2}")
        @CsvSource(delimiter = '|', textBlock = """
            4556123498761234      | '{keep-last: 4}'                       | ************1234
            contact@example.com   | '{keep-first: 2, keep-last: 4}'        | co*************.com
            0612345678            | '{keep-last: 2, mask-char: X}'         | XXXXXXXX78
            1234                  | '{keep-last: 4}'                       | ****
            12                    | '{keep-first: 1, keep-last: 1}'        | **
            Zoë                   | '{}'                                   | ***
            """)
        void masks_the_middle_and_fails_closed_on_a_short_value(String in, String params, String out) {
            assertThat(factory.compile(params(params)).format(in)).isEqualTo(out);
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource(delimiter = '|', textBlock = """
            a negative keep      | '{keep-last: -1}'         | keep-last must be a non-negative integer
            a two-character mask | '{mask-char: "**"}'       | mask-char must be exactly one character
            an unknown parameter | '{columns: [a]}'          | unknown parameter 'columns'
            """)
        void refuses_at_apply(String why, String params, String message) {
            assertThatThrownBy(() -> factory.compile(params(params)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
        }
    }
}

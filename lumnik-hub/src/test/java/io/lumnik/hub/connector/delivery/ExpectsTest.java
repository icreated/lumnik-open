package io.lumnik.hub.connector.delivery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.DayOfWeek;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code spec.expects} of a csv-file connector (#2274): its deadlines, its fingerprint, its refusals. */
class ExpectsTest {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private static JsonNode yaml(String text) {
        try {
            return YAML.readTree(text);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static Expects expects(String text) {
        return Expects.of(yaml(text));
    }

    @Test
    void a_weekday_list_makes_friday_to_monday_one_window() {
        Expects e = expects("{every: day, by: '07:00', zone: Europe/Paris, on: [mon, tue, wed, thu, fri]}");

        assertThat(e.previousDeadline(Instant.parse("2026-12-07T06:00:00Z")))
            .isEqualTo(Instant.parse("2026-12-04T06:00:00Z"));
        assertThat(e.firstDeadlineAfter(Instant.parse("2026-12-04T06:00:00Z")))
            .isEqualTo(Instant.parse("2026-12-07T06:00:00Z"));
        assertThat(e.lastDeadlineAtOrBefore(Instant.parse("2026-12-06T12:00:00Z")))
            .isEqualTo(Instant.parse("2026-12-04T06:00:00Z"));
        assertThat(e.lastDeadlineAtOrBefore(Instant.parse("2026-12-07T06:00:00Z")))
            .isEqualTo(Instant.parse("2026-12-07T06:00:00Z"));
    }

    @Test
    void a_deadline_is_local_time_through_dst() {
        Expects e = expects("{every: day, by: '02:30', zone: Europe/Paris}");

        // 2027-03-28: 02:30 does not exist in Paris, the deadline moves forward to 03:30 CEST
        assertThat(e.firstDeadlineAfter(Instant.parse("2027-03-27T12:00:00Z")))
            .isEqualTo(Instant.parse("2027-03-28T01:30:00Z"));
        // 2026-10-25: 02:30 happens twice, the deadline is the first (CEST)
        assertThat(e.firstDeadlineAfter(Instant.parse("2026-10-24T12:00:00Z")))
            .isEqualTo(Instant.parse("2026-10-25T00:30:00Z"));
        // and only once: the next one is the following day
        assertThat(e.firstDeadlineAfter(Instant.parse("2026-10-25T00:30:00Z")))
            .isEqualTo(Instant.parse("2026-10-26T01:30:00Z"));
    }

    @Test
    void defaults_fill_the_fingerprint() {
        String plain = expects("{every: day, by: '07:00'}").fingerprint();

        assertThat(expects("{every: day, by: '07:00', zone: UTC, on: [sun, mon, tue, wed, thu, fri, sat]}")
            .fingerprint()).isEqualTo(plain);
        assertThat(expects("{every: day, by: '07:00', on: [fri, mon]}").fingerprint())
            .isEqualTo(expects("{every: day, by: '07:00', on: [mon, fri]}").fingerprint());
        assertThat(expects("{every: day, by: '07:01'}").fingerprint()).isNotEqualTo(plain);
        assertThat(expects("{every: day, by: '07:00', zone: Europe/Paris}").fingerprint()).isNotEqualTo(plain);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = ';', quoteCharacter = '"', value = {
        "{every: week, by: '07:00'};every: only 'day' is understood",
        "{by: '07:00'};every: only 'day' is understood",
        "{every: day, by: '7:00'};by: a time of day as HH:MM",
        "{every: day, by: '24:00'};by: a time of day as HH:MM",
        "{every: day, by: ' 07:00'};by: a time of day as HH:MM",
        "{every: day};by: a time of day as HH:MM",
        "{every: day, by: '07:00', zone: ''};zone: a time zone",
        "{every: day, by: '07:00', zone: '   '};zone: a time zone",
        "{every: day, by: '07:00', zone: Mars/Olympus};'zone' is not a time zone",
        "{every: day, by: '07:00', on: []};on: one or more days",
        "{every: day, by: '07:00', on: [mon, mon]};on: one or more days",
        "{every: day, by: '07:00', on: [monday]};on: one or more days",
        "{every: day, by: '07:00', on: mon};on: one or more days"})
    void a_malformed_expectation_says_why(String manifest, String reason) {
        assertThat(Expects.whyNot(yaml(manifest))).anySatisfy(w -> assertThat(w).startsWith(reason));
        assertThatThrownBy(() -> Expects.of(yaml(manifest))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a_well_formed_expectation_has_no_problem() {
        assertThat(Expects.whyNot(yaml("{every: day, by: '07:00', zone: Europe/Paris, on: [mon, fri]}"))).isEmpty();
    }

    /**
     * {@code zone:} or {@code on:} with nothing after it is the key left out, as the apply door reads it: UTC, every day.
     * Read otherwise, the stored expectation is no expectation, and its deliveries are never judged.
     */
    @Test
    void an_empty_zone_or_on_is_its_default() {
        JsonNode empty = yaml("{every: day, by: '07:00', zone: , on: }");

        assertThat(Expects.whyNot(empty)).isEmpty();
        Expects e = Expects.of(empty);
        assertThat(e.zone()).isEqualTo(expects("{every: day, by: '07:00'}").zone());
        assertThat(e.on()).containsExactlyInAnyOrder(DayOfWeek.values());
        assertThat(e.fingerprint()).isEqualTo(expects("{every: day, by: '07:00'}").fingerprint());
        assertThat(Expects.stored("{\"every\": \"day\", \"by\": \"07:00\", \"zone\": null, \"on\": null}"))
            .contains(e);
    }

    /** #2361: the sentence is free text, kept without its padding; absent or {@code message:} is the English one. */
    @Test
    void a_declared_message_is_read_without_its_padding() {
        assertThat(expects("{every: day, by: '07:00', message: '  Export du {day} non reçu  '}").message())
            .isEqualTo("Export du {day} non reçu");
        assertThat(expects("{every: day, by: '07:00'}").message()).isNull();
        assertThat(expects("{every: day, by: '07:00', message: }").message()).isNull();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = ';', quoteCharacter = '"', value = {
        "'';message: a sentence",
        "'   ';message: a sentence",
        "42;message: a sentence",
        "[a, b];message: a sentence",
        "'non reçu le {jour}';message: {jour} is not one of {by}, {zone}, {day}, {last_file}",
        "'{by} {lastfile}';message: {lastfile} is not one of",
        "'{ day }{Day}';message: {Day} is not one of"})
    void a_message_the_sentence_cannot_say_is_refused_naming_why(String message, String reason) {
        assertThat(Expects.whyNotMessage(yaml(message))).hasValueSatisfying(w -> assertThat(w).startsWith(reason));
    }

    @Test
    void every_name_of_the_judgment_is_a_placeholder() {
        assertThat(Expects.whyNotMessage(yaml("'{by} ({zone}) {day} : {last_file}'"))).isEmpty();
    }

    /** The words are not when a file is expected: rewording them is not a new expectation, nor a malformed one. */
    @Test
    void the_message_is_not_part_of_the_expectation() {
        String plain = expects("{every: day, by: '07:00'}").fingerprint();

        assertThat(expects("{every: day, by: '07:00', message: 'Export du {day} non reçu'}").fingerprint())
            .isEqualTo(plain);
        assertThat(Expects.whyNot(yaml("{every: day, by: '07:00', message: '{jour}'}"))).isEmpty();
        assertThat(expects("{every: day, by: '07:00', message: '{jour}'}").message()).isNull();
    }
}

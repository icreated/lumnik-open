package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.metric.MetricObservation;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Array;
import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Struct;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;
import org.postgresql.util.PGobject;

/**
 * #2150, #2180: a metric is cited by the answer's rows, not by its SQL. The SQL names the candidate views; every
 * non-null scalar of a row is a claim, and a view cites a row only when one of its rows holds all of its claims.
 */
class MetricReadsTest {

    private static final String VIEW = "connector.metric_x";
    private static final String ONE_ROW = "connector.metric_y";

    /**
     * What one view's probe found: the answer rows one of its rows holds whole, each with its measures there; the
     * view's measures are numbers.
     */
    private static MetricReads.Held held(Map<Integer, Set<String>> rows) {
        return held(rows, MetricReads.Family.NUMBER);
    }

    /** The same, over a view whose measures are of {@code kind}. */
    private static MetricReads.Held held(Map<Integer, Set<String>> rows, MetricReads.Family kind) {
        return new MetricReads.Held(rows, Set.of(kind), 1, false);
    }

    private static Map<String, MetricReads.Held> viewHolds(Map<Integer, Set<String>> rows) {
        return Map.of(VIEW, held(rows));
    }

    /** Two views, in this order: {@link #VIEW}, then {@link #ONE_ROW}. */
    private static Map<String, MetricReads.Held> twoViews(Map<Integer, Set<String>> first,
                                                           Map<Integer, Set<String>> second) {
        Map<String, MetricReads.Held> views = new LinkedHashMap<>();
        views.put(VIEW, held(first));
        views.put(ONE_ROW, held(second));
        return views;
    }

    static Stream<Arguments> cited() {
        Map<String, MetricReads.Held> both = new LinkedHashMap<>();
        both.put(VIEW, held(Map.of(0, Set.of("open_orders"))));
        both.put(ONE_ROW, held(Map.of(1, Set.of("total"))));
        return Stream.of(
            Arguments.of("(Vis, 7) where qty holds the 7: covered, cites qty", rows(row("article", "Vis", "n", 7)),
                viewHolds(Map.of(0, Set.of("qty"))), Map.of(VIEW, Set.of("qty"))),
            Arguments.of("a row showing nothing of a measure's kind (a digit-less label) is covered as a dimension",
                rows(row("article", "Vis", "n", 7), row("article", "Écrou", "n", null)),
                viewHolds(Map.of(0, Set.of("qty"), 1, Set.of())), Map.of(VIEW, Set.of("qty"))),
            Arguments.of("a row one view holds on dimensions only is covered by the other's measure",
                rows(row("article", "Écrou", "n", 3), row("article", "Vis", "n", 7)),
                twoViews(Map.of(0, Set.of(), 1, Set.of("qty")), Map.of(0, Set.of("total"))),
                Map.of(VIEW, Set.of("qty"), ONE_ROW, Set.of("total"))),
            Arguments.of("one row matched with a measure", rows(row("open_amount", 250)),
                viewHolds(Map.of(0, Set.of("open_amount"))), Map.of(VIEW, Set.of("open_amount"))),
            Arguments.of("two matched rows: the union of their measures",
                rows(row("open_amount", 250), row("open_orders", 3)),
                viewHolds(Map.of(0, Set.of("open_amount"), 1, Set.of("open_orders"))),
                Map.of(VIEW, Set.of("open_amount", "open_orders"))),
            Arguments.of("each row held by its own view", rows(row("open_orders", 3), row("total", 380)), both,
                Map.of(VIEW, Set.of("open_orders"), ONE_ROW, Set.of("total"))),
            Arguments.of("a row of NULLs between two matched rows is skipped",
                rows(row("open_amount", 250), row("open_amount", null), row("open_amount", 30)),
                viewHolds(Map.of(0, Set.of("open_amount"), 2, Set.of("open_amount"))),
                Map.of(VIEW, Set.of("open_amount"))),
            Arguments.of("a text answer: (Ecrou, A) held with a text measure", rows(row("name", "\u00c9crou", "abc", "A")),
                Map.of(VIEW, held(Map.of(0, Set.of("abc_class")), MetricReads.Family.TEXT)),
                Map.of(VIEW, Set.of("abc_class"))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cited")
    void cited(String what, List<Map<String, Object>> rows, Map<String, MetricReads.Held> held,
               Map<String, Set<String>> expected) {
        assertThat(MetricReads.witnessed(answer(rows), held)).isEqualTo(expected);
    }

    static Stream<Arguments> notCited() {
        Map<String, MetricReads.Held> uncited = new LinkedHashMap<>();
        uncited.put(VIEW, held(Map.of(0, Set.of("open_amount"))));
        uncited.put(ONE_ROW, held(Map.of(1, Set.of())));
        return Stream.of(
            Arguments.of("(Écrou, 3) where only warehouse_id holds the 3: not covered",
                rows(row("article", "Écrou", "n", 3)), viewHolds(Map.of(0, Set.of()))),
            Arguments.of("each row passes on its own: (Vis, 7) by qty never covers (Écrou, 3) by warehouse_id",
                rows(row("article", "Vis", "n", 7), row("article", "Écrou", "n", 3)),
                viewHolds(Map.of(0, Set.of("qty"), 1, Set.of()))),
            Arguments.of("a formatted number (36.00 EUR) held by a dimension only: not covered",
                rows(row("article", "Vis", "n", 7), row("article", "Écrou", "n", "36.00 EUR")),
                viewHolds(Map.of(0, Set.of("qty"), 1, Set.of()))),
            Arguments.of("one view's measure never covers a row another view holds on dimensions only",
                rows(row("article", "Écrou", "n", 3), row("article", "Vis", "n", 7)),
                twoViews(Map.of(0, Set.of(), 1, Set.of("qty")), Map.of(1, Set.of("total")))),
            Arguments.of("a claimed row only an uncited view holds (on a dimension): it is not covered",
                rows(row("open_amount", 250), row("segment", "retail")), uncited),
            Arguments.of("a claimed row no view holds whole (the mis-association)",
                rows(row("name", "Vis", "abc", "A"), row("name", "\u00c9crou", "abc", "A")),
                viewHolds(Map.of(0, Set.of("abc_class")))),
            Arguments.of("a row matched only on a dimension", rows(row("year", 2026)), viewHolds(Map.of(0, Set.of()))),
            Arguments.of("a vetoed answer", rows(row("open_amount", 250, "x", Double.NaN)),
                viewHolds(Map.of(0, Set.of("open_amount")))),
            Arguments.of("no claim at all", rows(row("open_amount", null)),
                viewHolds(Map.of(0, Set.of("open_amount")))),
            Arguments.of("two views, one row each holds in part: neither matches it", rows(row("total", 380, "orders", 3)),
                Map.of(VIEW, held(Map.of()), ONE_ROW, held(Map.of()))),
            Arguments.of("a pivot row no view holds whole", rows(row("a", 1, "b", 2, "c", 3)),
                viewHolds(Map.of())),
            Arguments.of("a constant 'Total' row beside a matched one",
                rows(row("open_amount", 250), row("label", "Total")),
                viewHolds(Map.of(0, Set.of("open_amount")))),
            Arguments.of("no candidate", rows(row("open_amount", 250)), Map.of()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("notCited")
    void notCited(String what, List<Map<String, Object>> rows, Map<String, MetricReads.Held> held) {
        assertThat(MetricReads.witnessed(answer(rows), held)).isEmpty();
    }

    static Stream<String> oversized() {
        // the last two pass the pattern and the length, and no BigDecimal holds them (NumberFormatException)
        return Stream.of("1e999999999", "1".repeat(70), "-1E-2000", " 1E+1001 ", "1e99999999999", "1.5e-2147483647");
    }

    /**
     * A number written as text that is too long (over 64 characters) or too wide (a scale or a precision past 1000) is
     * never parsed past that check: it is not checked, so it cancels every citation, at once, and nothing is probed.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("oversized")
    @Timeout(1)
    void anOversizedNumberAsTextCancelsEveryCitationAtOnce(String text) {
        assertVetoed(rows(row("open_amount", new BigDecimal("250"), "x", text)));
    }

    /** A veto carries nothing: no row, no claim. */
    private static void assertVetoed(List<Map<String, Object>> rows) {
        MetricReads.Answer answer = answer(rows);
        assertThat(answer.vetoed()).isTrue();
        assertThat(answer.rows()).isEmpty();
    }

    static Stream<Object> unreadable() {
        return Stream.of(pgObject("jsonb", "250"), pgObject("json", "{}"), Mockito.mock(Array.class),
            pgObject("interval", "3 days"), Double.NaN, Float.POSITIVE_INFINITY);
    }

    /** A json, an array, an interval, a NaN or an infinity beside a claim cancels every citation. */
    @ParameterizedTest
    @MethodSource("unreadable")
    void anUnreadableCellBesideAClaimVetoes(Object cell) {
        assertVetoed(rows(row("open_amount", new BigDecimal("250"), "x", cell)));
    }

    /** A text holding a digit, past 256 characters, is never bound to the probe: it cancels every citation. */
    @Test
    void aLongTextWithADigitCancelsEveryCitation() {
        assertVetoed(rows(row("open_amount", new BigDecimal("250"), "note", "a".repeat(256) + "7")));
        MetricReads.Answer kept = answer(rows(row("open_amount", new BigDecimal("250"), "note",
            "a".repeat(255) + "7")));
        assertThat(kept.vetoed()).isFalse();
        assertThat(kept.rows().get(0).claims()).hasSize(2);
    }

    /** The same bound holds for a numeric cell. */
    @Test
    @Timeout(1)
    void anOversizedNumericCellCancelsEveryCitation() {
        assertVetoed(rows(row("open_amount", new BigDecimal("250"), "x", new BigDecimal("1E-2000"))));
        assertVetoed(rows(row("x", new BigDecimal("9".repeat(1001)))));
        MetricReads.Answer kept = answer(rows(row("x", new BigDecimal("9".repeat(1000)))));
        assertThat(kept.vetoed()).isFalse();
        assertThat(kept.rows().get(0).claims()).hasSize(1);
    }

    private static List<MetricReads.Claim> forms(MetricReads.Family family, String value) {
        return List.of(new MetricReads.Claim(family, value));
    }

    /** A timestamp's two forms: its wall clock, read in UTC as {@code TemporalText.read} gives it, and its instant, both to the microsecond. */
    private static List<MetricReads.Claim> timestamp(Timestamp ts, String wallClock) {
        String utc = LocalDateTime.ofInstant(ts.toInstant(), ZoneOffset.UTC)
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS"));
        return List.of(new MetricReads.Claim(MetricReads.Family.WALL_CLOCK, wallClock),
            new MetricReads.Claim(MetricReads.Family.INSTANT, utc));
    }

    static Stream<Arguments> claims() {
        MetricReads.Family n = MetricReads.Family.NUMBER;
        MetricReads.Family t = MetricReads.Family.TEXT;
        return Stream.of(
            Arguments.of(250L, forms(n, "250")),
            Arguments.of(new BigDecimal("250.00"), forms(n, "250")),
            Arguments.of(250.0, forms(n, "250")),
            Arguments.of(new BigDecimal("0.000"), forms(n, "0")),
            // as trim_scale(1E+3::numeric)::text prints it: plain digits, never an exponent
            Arguments.of(new BigDecimal("1E+3"), forms(n, "1000")),
            Arguments.of(" 250 ", List.of(new MetricReads.Claim(n, "250"), new MetricReads.Claim(t, " 250 "))),
            Arguments.of("\u00c9crou", forms(t, "\u00c9crou")),
            Arguments.of("36.00 EUR", forms(t, "36.00 EUR")),
            Arguments.of('A', forms(t, "A")),
            Arguments.of(true, forms(MetricReads.Family.BOOLEAN, "true")),
            Arguments.of(UUID.fromString("0A0B0C0D-0000-4000-8000-00000000000A"),
                forms(MetricReads.Family.UUID, "0a0b0c0d-0000-4000-8000-00000000000a")),
            Arguments.of(Date.valueOf("2026-03-01"), forms(MetricReads.Family.DATE, "2026-03-01")),
            Arguments.of(LocalDate.of(2026, 3, 1), forms(MetricReads.Family.DATE, "2026-03-01")),
            Arguments.of(Timestamp.from(Instant.parse("2026-03-01T10:15:30.5Z")),
                timestamp(Timestamp.from(Instant.parse("2026-03-01T10:15:30.5Z")), "2026-03-01T10:15:30.500000")),
            // PostgreSQL holds microseconds, which to_char(..., 'US') prints as they are
            Arguments.of(Timestamp.from(Instant.parse("2026-03-01T10:15:30.123456Z")),
                timestamp(Timestamp.from(Instant.parse("2026-03-01T10:15:30.123456Z")), "2026-03-01T10:15:30.123456")),
            // finer than any PostgreSQL value: cut at the microsecond, never rounded up to another one
            Arguments.of(Timestamp.from(Instant.parse("2026-03-01T10:15:30.123456789Z")),
                timestamp(Timestamp.from(Instant.parse("2026-03-01T10:15:30.123456Z")), "2026-03-01T10:15:30.123456")),
            Arguments.of(OffsetDateTime.parse("2026-03-01T10:00+02:00"),
                forms(MetricReads.Family.INSTANT, "2026-03-01T08:00:00.000000")),
            Arguments.of(LocalDateTime.of(2026, 3, 1, 10, 0),
                forms(MetricReads.Family.WALL_CLOCK, "2026-03-01T10:00:00.000000")));
    }

    /** Every non-null scalar is a claim, normalised to the text the probe compares. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("claims")
    void aCellBecomesItsClaim(Object cell, List<MetricReads.Claim> forms) {
        assertThat(answer(rows(row("x", cell))).rows().get(0).claims()).containsExactly(forms);
    }

    static Stream<Arguments> kinds() {
        MetricReads.Family number = MetricReads.Family.NUMBER;
        MetricReads.Family date = MetricReads.Family.DATE;
        return Stream.of(
            Arguments.of(7, number, true),
            Arguments.of(" 250 ", number, true),
            Arguments.of("36.00 EUR", number, true),   // a formatted number
            Arguments.of("79.8 %", number, true),
            Arguments.of("Écrou", number, false),
            Arguments.of(true, number, false),
            Arguments.of(LocalDate.of(2026, 3, 1), number, false),
            Arguments.of("Écrou", MetricReads.Family.TEXT, true),
            Arguments.of(" 250 ", MetricReads.Family.TEXT, true),
            Arguments.of(7, MetricReads.Family.TEXT, false),
            Arguments.of(LocalDate.of(2026, 3, 1), date, true),
            Arguments.of(Timestamp.valueOf("2026-03-01 10:00:00"), date, true),
            Arguments.of(OffsetDateTime.parse("2026-03-01T10:00:00Z"), MetricReads.Family.WALL_CLOCK, true),
            Arguments.of(LocalDate.of(2026, 3, 1), MetricReads.Family.INSTANT, true),
            Arguments.of("2026-03-01", date, false),
            Arguments.of(true, MetricReads.Family.BOOLEAN, true),
            Arguments.of("true", MetricReads.Family.BOOLEAN, false),
            Arguments.of(UUID.fromString("0a0b0c0d-0000-4000-8000-00000000000a"), MetricReads.Family.UUID, true),
            Arguments.of(true, MetricReads.Family.UUID, false));
    }

    /**
     * Whether a claim is of a measure's kind, by the witness's own families: a number, or a text holding a digit (a
     * formatted number), for a number measure; a text for a text one; any date, wall clock or instant for a temporal
     * one; the same family for a boolean or a uuid.
     */
    @ParameterizedTest(name = "{0} of {1}: {2}")
    @MethodSource("kinds")
    void aClaimIsOfAMeasuresKindByItsFamily(Object cell, MetricReads.Family measure, boolean expected) {
        List<MetricReads.Claim> forms = answer(rows(row("x", cell))).rows().get(0).claims().get(0);
        assertThat(MetricReads.ofKind(forms, measure)).isEqualTo(expected);
    }

    @Test
    void aNullClaimsNothingAndARowOfNullsHasNoClaim() {
        MetricReads.Answer answer = answer(rows(row("x", null, "y", null), row("x", 1)));
        assertThat(answer.rows().get(0).claims()).isEmpty();
        assertThat(answer.rows().get(1).claims()).hasSize(1);
        assertThat(answer(rows(row("x", null))).anything()).isFalse();
        assertThat(answer(rows(row("x", "retail"))).anything()).isTrue();
    }

    /** A text is a claim up to MAX_CODE characters, a digit or not; past it, nothing can be checked. */
    @Test
    void aDigitlessTextLongerThanMaxCodeVetoes() {
        assertThat(answer(rows(row("x", "x".repeat(257)))).vetoed()).isTrue();
        assertThat(answer(rows(row("x", "x".repeat(256)))).vetoed()).isFalse();
    }

    @Test
    void aTimeOfDayVetoes() {
        assertThat(answer(rows(row("x", LocalTime.NOON))).vetoed()).isTrue();
        assertThat(answer(rows(row("x", Time.valueOf("12:00:00")))).vetoed()).isTrue();
    }

    /**
     * Only a plain scalar is left alone: a boolean, a date, a time, a uuid. An xml, a record, bytes or any other value
     * is not read, so it cancels every citation.
     */
    @Test
    void anyValueThatIsNoPlainScalarCancelsEveryCitation() {
        for (Object opaque : List.of(Mockito.mock(SQLXML.class), Mockito.mock(Struct.class), new byte[] {1},
            new Object()))
            assertVetoed(rows(row("open_amount", new BigDecimal("250"), "x", opaque)));
        for (Object plain : List.of(true, LocalDate.of(2026, 8, 14), Timestamp.valueOf("2026-08-14 10:00:00"),
            OffsetDateTime.parse("2026-08-14T10:00:00Z"), UUID.randomUUID()))
            assertThat(answer(rows(row("open_amount", new BigDecimal("250"), "x", plain))).vetoed())
                .as(plain.getClass().getSimpleName()).isFalse();
    }

    /**
     * Every probe of one Ask shares one budget: once it is spent, no statement runs, and each candidate left could not
     * tell, so its metric is named as possibly disputed.
     */
    @Test
    void aSpentBudgetProbesNothingAndEveryCandidateCouldNotTell() {
        Connection c = Mockito.mock(Connection.class);
        SchemaCard card = new SchemaCard("desk", List.of(new SchemaCard.Table(VIEW, "Open orders", List.of(
            new SchemaCard.Column("open_amount", "numeric", "open_amount")), null, List.of(), false,
            List.of("open_amount"))));

        assertThat(MetricReads.probe(c, card, Set.of(VIEW), answer(rows(row("open_amount", 250))), Set.of(),
            Duration.ZERO)).containsExactly(MetricObservation.unknown(VIEW));
        Mockito.verifyNoInteractions(c);
    }

    /**
     * A {@code double} or a {@code real} reads as PostgreSQL casts it to {@code numeric}, which is how the probe compares
     * those columns: 15 significant digits for a {@code double}, 6 for a {@code real}.
     */
    @Test
    void floatsReadAsPostgresCastsThemToNumeric() {
        assertThat(MetricReads.number(1.2345678f)).isEqualByComparingTo("1.23457");
        assertThat(MetricReads.number(0.1f + 0.2f)).isEqualByComparingTo("0.3");
        assertThat(MetricReads.number(0.1 + 0.2)).isEqualByComparingTo("0.300000000000000");
        assertThat(MetricReads.number(1e300)).isEqualByComparingTo("1.00000000000000E+300");
    }

    @Test
    void numbersOfEveryJdbcTypeCompareByValue() {
        assertThat(Stream.of(30, 30L, (short) 30, 30.0, 30.0f, new BigDecimal("30.000"), BigInteger.valueOf(30))
            .map(MetricReads::number)).allSatisfy(n -> assertThat(n).isEqualByComparingTo("30"));
        assertThat(MetricReads.number(0.1)).isEqualByComparingTo("0.1");
        assertThat(MetricReads.number(0.1f)).isEqualByComparingTo("0.1");
        assertThat(MetricReads.number(Double.POSITIVE_INFINITY)).isNull();
    }

    /**
     * A card type as {@code format_type} names it, by the family of the claims it can hold; absent (empty) for a type
     * no claim compares with. The hub's one classifier decides numbers and texts, the typmod dropped.
     */
    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(nullValues = "absent", value = {
        "numeric, NUMBER",
        "'numeric(18,4)', NUMBER",
        "integer, NUMBER",
        "bigint, NUMBER",
        "real, NUMBER",
        "double precision, NUMBER",
        "text, TEXT",
        "'character varying(20)', TEXT",
        "'varchar(20)', TEXT",
        "bpchar, TEXT",
        "'character(6)', TEXT",
        "date, DATE",
        "timestamp without time zone, WALL_CLOCK",
        "'timestamp(3) without time zone', WALL_CLOCK",
        "timestamp with time zone, INSTANT",
        "'timestamp(6) with time zone', INSTANT",
        "boolean, BOOLEAN",
        "uuid, UUID",
        "jsonb, absent",
        "interval, absent",
        "time without time zone, absent",
        // an array is no scalar, whatever its elements: no claim is compared with it
        "'integer[]', absent",
        "'numeric(10,2)[]', absent",
        "'character varying(20)[]', absent",
        "'timestamp without time zone[]', absent",
        "'timestamp with time zone[]', absent",
        "'timestamptz[]', absent",
    })
    void theColumnsAreClassifiedByFamily(String pgType, MetricReads.Family family) {
        assertThat(MetricReads.family(pgType)).isEqualTo(Optional.ofNullable(family));
    }

    /**
     * The columns a view brings to the witness come from the card: each one a claim can sit in, in the card's order,
     * by family, and its measures among them. None for a view the card does not hold, or none of whose measures a
     * claim can sit in: it has nothing to cite.
     */
    @Test
    void theColumnsAreTheCardsOwn() {
        SchemaCard card = new SchemaCard("desk", List.of(
            new SchemaCard.Table(VIEW, "Open orders", List.of(
                new SchemaCard.Column("segment", "text", "segment"),
                new SchemaCard.Column("account", "character varying(12)", "account"),
                new SchemaCard.Column("month", "timestamp without time zone", "month"),
                new SchemaCard.Column("payload", "jsonb", "payload"),
                new SchemaCard.Column("year", "integer", "year"),
                new SchemaCard.Column("open_amount", "numeric(18,4)", "open_amount"),
                new SchemaCard.Column("open_orders", "bigint", "open_orders"),
                new SchemaCard.Column("ratio", "double precision", "ratio"),
                new SchemaCard.Column("first_order", "date", "first_order")), null, List.of(), false,
                List.of("open_amount", "open_orders", "first_order", "payload")),
            new SchemaCard.Table("connector.metric_words", "Words", List.of(
                new SchemaCard.Column("segment", "text", "segment")), null, List.of(), false, List.of())));

        MetricReads.Columns columns = MetricReads.columns(card, VIEW).orElseThrow();

        assertThat(columns.family()).containsExactly(entry("segment", MetricReads.Family.TEXT),
            entry("account", MetricReads.Family.TEXT), entry("month", MetricReads.Family.WALL_CLOCK),
            entry("year", MetricReads.Family.NUMBER), entry("open_amount", MetricReads.Family.NUMBER),
            entry("open_orders", MetricReads.Family.NUMBER), entry("ratio", MetricReads.Family.NUMBER),
            entry("first_order", MetricReads.Family.DATE));
        assertThat(columns.measures()).containsExactlyInAnyOrder("open_amount", "open_orders", "first_order");
        assertThat(columns.names()).as("every name the card gives a column, a claim can sit in it or not, and the "
                + "dispute column the card does not list")
            .containsExactly("segment", "account", "month", "payload", "year", "open_amount", "open_orders", "ratio",
                "first_order", "_disputed");
        assertThat(MetricReads.columns(card, "connector.metric_words")).isEmpty();
        assertThat(MetricReads.columns(card, "connector.metric_gone")).isEmpty();
    }

    /**
     * A view of an article, a warehouse number, a quantity (its measure) and a payload (a json no claim sits in): in
     * its columns' order, article is 1, warehouse_id 2, qty 3.
     */
    private static MetricReads.Columns stock() {
        SchemaCard card = new SchemaCard("desk", List.of(new SchemaCard.Table(VIEW, "Stock", List.of(
            new SchemaCard.Column("article", "text", "article"),
            new SchemaCard.Column("warehouse_id", "integer", "warehouse_id"),
            new SchemaCard.Column("qty", "numeric", "qty"),
            new SchemaCard.Column("payload", "jsonb", "payload")), null, List.of(), false, List.of("qty"))));
        return MetricReads.columns(card, VIEW).orElseThrow();
    }

    /**
     * Where a claim of an answer column may sit in a view (#2180), by where the column comes from and its label. Read
     * as it is from the view: in its own column, whatever name of its own it is given; an alias swap when it is named
     * like another of the view's columns, the dispute column included; none of the view's when no claim sits in it
     * ({@code _disputed}, a json). Read from another relation, an entity or another metric: none of the view's.
     * Computed: in the column it is named after, or none of the view's when no claim sits there; under a name of its
     * own, in any measure.
     */
    @ParameterizedTest(name = "{0}.{1} AS {2}: {3}")
    @CsvSource(nullValues = "computed", value = {
        "connector.metric_x, qty, qty, 3",
        "connector.metric_x, article, article, 1",
        "connector.metric_x, qty, stock, 3",
        "connector.metric_x, qty, warehouse_id, swapped",
        "connector.metric_x, warehouse_id, qty, swapped",
        "connector.metric_x, qty, payload, swapped",
        "connector.metric_x, qty, _disputed, swapped",
        "connector.metric_x, _disputed, _disputed, elsewhere",
        "connector.metric_x, payload, payload, elsewhere",
        "connector.v_order, qty, qty, elsewhere",
        "connector.metric_y, qty, qty, elsewhere",
        "computed, computed, qty, 3",
        "computed, computed, warehouse_id, 2",
        "computed, computed, sum, any measure",
        "computed, computed, nb_commandes, any measure",
        "computed, computed, payload, elsewhere",
        "computed, computed, _disputed, elsewhere",
    })
    void eachAnswerColumnIsBoundToAColumnOfTheView(String relation, String column, String label, String expected) {
        int binding = switch (expected) {
            case "any measure" -> MetricReads.ANY_MEASURE;
            case "elsewhere" -> MetricReads.ELSEWHERE;
            case "swapped" -> MetricReads.SWAPPED;
            default -> Integer.parseInt(expected);
        };
        assertThat(MetricReads.binding(new MetricReads.AnswerColumn(label, relation, column), VIEW, stock()))
            .isEqualTo(binding);
    }

    /**
     * Per column of the view, what its cells may hold (#2180): a column an answer column is bound to, that one's claim
     * only; a measure none is bound to, a computed value of a name of its own; any other column, nothing. So a sum of
     * a name of its own never sits in the quantity shown beside it, nor in the warehouse number.
     */
    @Test
    void aViewsCellsHoldOnlyWhatTheAnswerColumnsAreBoundTo() {
        MetricReads.Binding shown = MetricReads.Binding.of(List.of(
            new MetricReads.AnswerColumn("article", VIEW, "article"), new MetricReads.AnswerColumn("stock", VIEW, "qty"),
            MetricReads.AnswerColumn.computed("sum")), VIEW, stock());
        MetricReads.Binding computed = MetricReads.Binding.of(List.of(MetricReads.AnswerColumn.computed("article"),
            MetricReads.AnswerColumn.computed("sum")), VIEW, stock());

        assertThat(shown.shown()).containsExactly(1, 3, MetricReads.ANY_MEASURE);
        assertThat(shown.cells()).containsExactly(1, MetricReads.ELSEWHERE, 3);
        assertThat(computed.shown()).containsExactly(1, MetricReads.ANY_MEASURE);
        assertThat(computed.cells()).containsExactly(1, MetricReads.ELSEWHERE, MetricReads.ANY_MEASURE);
    }

    /**
     * An alias swap is the column's (#2180): the view holds no row of the answer, not even one whose swapped cell is
     * NULL and whose article alone is claimed. A NULL from another relation (an outer join's empty side) claims
     * nothing: that row is asked with its article where it sits.
     */
    @Test
    void anAliasSwapHoldsNoRowWhereANullFromElsewhereClaimsNothing() {
        MetricReads.RowClaims articleOnly = new MetricReads.RowClaims(List.of(0),
            List.of(forms(MetricReads.Family.TEXT, "Vis")));
        MetricReads.Binding swapped = MetricReads.Binding.of(List.of(
            new MetricReads.AnswerColumn("article", VIEW, "article"),
            new MetricReads.AnswerColumn("warehouse_id", VIEW, "qty")), VIEW, stock());
        MetricReads.Binding outer = MetricReads.Binding.of(List.of(
            new MetricReads.AnswerColumn("article", VIEW, "article"),
            new MetricReads.AnswerColumn("order_no", "connector.v_order", "order_no")), VIEW, stock());

        assertThat(swapped.slots(articleOnly)).isNull();
        assertThat(outer.slots(articleOnly)).containsExactly(1);
    }

    /**
     * #2161: the card entry of a metric with {@code across} lists its across columns, so an across name is a name of
     * the view: the order value shown under the name of its share is an alias swap; the share read as it is sits in its
     * own column (code 1, order_value 2, weight 3).
     */
    @Test
    void anAcrossNameIsANameOfTheView() {
        MetricReads.Columns columns = products();

        assertThat(MetricReads.binding(new MetricReads.AnswerColumn("weight", VIEW, "order_value"), VIEW, columns))
            .isEqualTo(MetricReads.SWAPPED);
        assertThat(MetricReads.binding(new MetricReads.AnswerColumn("weight", VIEW, "weight"), VIEW, columns))
            .isEqualTo(3);
    }

    /**
     * #2187: an across column holds a claim read from it as it is, never a value computed under a name of its own: a
     * sum sits in the declared measure only (code 1, order_value 2, weight 3, weight_total 4), and the share read as it
     * is beside it in its own column. Both kinds of column are cited.
     */
    @Test
    void anAcrossColumnHoldsNoComputedValue() {
        MetricReads.Columns columns = products();
        MetricReads.Binding computed = MetricReads.Binding.of(List.of(MetricReads.AnswerColumn.computed("sum")), VIEW,
            columns);
        MetricReads.Binding shown = MetricReads.Binding.of(List.of(new MetricReads.AnswerColumn("weight", VIEW, "weight"),
            MetricReads.AnswerColumn.computed("sum")), VIEW, columns);

        assertThat(computed.cells()).containsExactly(MetricReads.ELSEWHERE, MetricReads.ANY_MEASURE,
            MetricReads.ELSEWHERE, MetricReads.ELSEWHERE);
        assertThat(shown.cells()).containsExactly(MetricReads.ELSEWHERE, MetricReads.ANY_MEASURE, 3,
            MetricReads.ELSEWHERE);
        assertThat(columns.family().keySet()).filteredOn(columns::cites)
            .containsExactly("order_value", "weight", "weight_total");
        assertThat(MetricReads.binding(MetricReads.AnswerColumn.computed("weight"), VIEW, columns))
            .as("computed under an across column's own name: none of the view's").isEqualTo(MetricReads.ELSEWHERE);
        assertThat(MetricReads.binding(MetricReads.AnswerColumn.computed("order_value"), VIEW, columns))
            .as("computed under a measure's name: in that measure").isEqualTo(2);
    }

    /**
     * #2248: an over_time column holds a claim read from it as it is; a value computed under its name (a sum over the
     * period's rows, an average of averages) is none of the view's, as an across column's is not.
     */
    @Test
    void anOverTimeColumnHoldsNoComputedValue() {
        String citation = "{\"title\":\"Demand\",\"grouped\":true,\"measures\":[{\"column\":\"quantite\","
            + "\"unit\":\"u\",\"expression\":\"sum(quantite)\",\"definition\":\"sum(quantite), by code\"}],"
            + "\"overTime\":[{\"entry\":\"demande\",\"of\":\"quantite\",\"period\":{\"unit\":\"week\","
            + "\"column\":\"ordered_on\",\"zone\":\"UTC\"},\"horizon\":4,\"definition\":\"series of quantite\","
            + "\"columns\":[{\"column\":\"demande_mean\",\"unit\":\"u\",\"role\":\"statistic\",\"meaning\":\"mean\"}]}]}";
        Map<String, String> types = new LinkedHashMap<>();
        types.put("code", "text");
        types.put("quantite", "numeric");
        types.put("demande_mean", "numeric");
        types.put("_disputed", "bigint");
        SchemaCard card = new SchemaCard("desk", List.of(MetricSchemaBuilder.entry("x", "Demand", types, citation,
            null)));
        MetricReads.Columns columns = MetricReads.columns(card, VIEW).orElseThrow();

        assertThat(MetricReads.binding(MetricReads.AnswerColumn.computed("demande_mean"), VIEW, columns))
            .isEqualTo(MetricReads.ELSEWHERE);
        assertThat(MetricReads.binding(new MetricReads.AnswerColumn("demande_mean", VIEW, "demande_mean"), VIEW,
            columns)).as("read as it is: its own column").isEqualTo(3);
        assertThat(columns.family().keySet()).filteredOn(columns::cites).containsExactly("quantite", "demande_mean");
    }

    /** A metric of products by code, its order value, and its share entry, as its card entry lists them. */
    private static MetricReads.Columns products() {
        String citation = "{\"title\":\"Products\",\"grouped\":true,\"measures\":[{\"column\":\"order_value\","
            + "\"unit\":\"EUR\",\"expression\":\"sum(amount)\",\"definition\":\"sum(amount), by code\"}],\"across\":["
            + "{\"entry\":\"weight\",\"definition\":\"share(order_value) over every group\",\"columns\":["
            + "{\"column\":\"weight\",\"unit\":\"%\",\"role\":\"share\",\"meaning\":\"this group's share of the total\"},"
            + "{\"column\":\"weight_total\",\"unit\":\"EUR\",\"role\":\"total\","
            + "\"meaning\":\"the total of order_value the share is taken of\"}]}]}";
        Map<String, String> types = new LinkedHashMap<>();
        types.put("code", "text");
        types.put("order_value", "numeric");
        types.put("weight", "numeric");
        types.put("weight_total", "numeric");
        types.put("_disputed", "bigint");
        SchemaCard card = new SchemaCard("desk", List.of(MetricSchemaBuilder.entry("x", "Products", types, citation,
            null)));
        return MetricReads.columns(card, VIEW).orElseThrow();
    }

    /** A card that lists no metric view names none, whatever the SQL names. */
    @Test
    void aCardWithoutAMetricViewHasNoneRead() {
        SchemaCard card = new SchemaCard("desk", List.of(
            new SchemaCard.Table(VIEW, "X", List.of(new SchemaCard.Column("segment", "text", "segment"))),
            new SchemaCard.Table("connector.v_order", "Order", List.of(new SchemaCard.Column("segment", "text", "s")))));
        SchemaCard entityOnly = new SchemaCard("desk", List.of(card.tables().get(1)));
        assertThat(MetricReads.viewsRead("SELECT * FROM connector.metric_x", entityOnly)).isEmpty();
        assertThat(MetricReads.viewsRead("SELECT * FROM connector.metric_x JOIN connector.v_order USING (segment)", card))
            .containsExactly(VIEW);
        assertThat(MetricReads.viewsRead("SELECT * FROM connector.metric_x", null)).isEmpty();
    }

    /** The answer of these rows, each column computed under the first row's labels: where it comes from is not read. */
    private static MetricReads.Answer answer(List<Map<String, Object>> rows) {
        List<MetricReads.AnswerColumn> columns = rows.isEmpty() ? List.of()
            : rows.get(0).keySet().stream().map(MetricReads.AnswerColumn::computed).toList();
        return MetricReads.answer(rows, columns);
    }

    @SafeVarargs
    private static List<Map<String, Object>> rows(Map<String, Object>... rows) {
        return new ArrayList<>(Arrays.asList(rows));
    }

    private static PGobject pgObject(String type, String value) {
        PGobject o = new PGobject();
        o.setType(type);
        try {
            o.setValue(value);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }

    /** A row as the Ask reads it: its labels in order, NULLs kept. */
    private static Map<String, Object> row(Object... labelsAndCells) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < labelsAndCells.length; i += 2) row.put((String) labelsAndCells[i], labelsAndCells[i + 1]);
        return row;
    }
}

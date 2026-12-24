package io.lumnik.hub.json;

import com.fasterxml.jackson.annotation.JsonView;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.api.connector.EndpointDto;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What the {@code ObjectMapper} Quarkus injects writes and reads, where Quarkus 4 would change it (#2591), pinned at
 * today's values. It is the mapper of every REST body, and of 29 classes; a dead letter's payload is among what they
 * store.
 *
 * <p>Measured on #2591: Quarkus 4.0.2.1 builds this mapper on Jackson 3.1.9, and each case below then reads or writes
 * otherwise. Each one names the Jackson 3 switch that holds today's form. Decided with Sergey: the hub keeps today's
 * forms, its leniency included. The day's customizer, a {@code JsonMapperBuilderCustomizer} (the read limits on a
 * {@code JsonFactoryBuilderCustomizer}), is written from this list. Red here after the upgrade means a switch is
 * missing from it, never a literal to update.
 */
@QuarkusTest
class InjectedMapperIT {

    @Inject ObjectMapper mapper;

    /**
     * Held by Quarkus's own settings on both lines; pinned because the audit trail and the events store these as text.
     */
    @Test
    void aDateIsIsoTextAndADurationANumber() throws Exception {
        Map<String, Object> times = new LinkedHashMap<>();
        times.put("instant", Instant.parse("2026-12-20T08:30:00.123456789Z"));
        times.put("offset", OffsetDateTime.parse("2026-12-20T09:30:00+01:00"));
        times.put("day", LocalDate.of(2026, 12, 20));
        times.put("duration", Duration.ofMinutes(90));

        assertThat(mapper.writeValueAsString(times)).isEqualTo("{\"instant\":\"2026-12-20T08:30:00.123456789Z\","
            + "\"offset\":\"2026-12-20T09:30:00+01:00\",\"day\":\"2026-12-20\",\"duration\":5400.000000000}");
    }

    /** {@code disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)}: a bean's properties in their declared order. */
    @Test
    void aBeansPropertiesAreWrittenInTheirDeclaredOrder() throws Exception {
        assertThat(mapper.writeValueAsString(new Bean())).isEqualTo("{\"zeta\":\"z\",\"alpha\":1}");
    }

    /**
     * {@code quarkus.jackson.fail-on-null-for-primitives=false}: a missing or {@code null} primitive reads as its
     * default. So a {@code PUT} of an endpoint without {@code enabled} disables it, today and after.
     */
    @Test
    void aMissingOrNullPrimitiveReadsAsItsDefault() throws Exception {
        assertThat(mapper.readValue("{\"name\":\"orders\"}", EndpointDto.class).enabled()).isFalse();
        assertThat(mapper.readValue("{\"name\":\"orders\",\"enabled\":null}", EndpointDto.class).enabled()).isFalse();
    }

    /** {@code quarkus.jackson.fail-on-trailing-tokens=false}: text after the value is ignored. */
    @Test
    void textAfterTheValueIsIgnored() throws Exception {
        assertThat(mapper.readTree("{\"a\":1} x")).isEqualTo(mapper.readTree("{\"a\":1}"));
        assertThat(mapper.readValue("{\"a\":1}{\"b\":2}", Map.class)).isEqualTo(Map.of("a", 1));
    }

    /** {@code enable(MapperFeature.USE_GETTERS_AS_SETTERS)}: a collection with a getter only is filled. */
    @Test
    void aCollectionWithAGetterOnlyIsFilled() throws Exception {
        assertThat(mapper.readValue("{\"items\":[\"a\"]}", GetterOnly.class).getItems()).containsExactly("a");
    }

    /** {@code enable(MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS)}: a final field without a creator is set. */
    @Test
    void aFinalFieldWithoutACreatorIsSet() throws Exception {
        assertThat(mapper.readValue("{\"name\":\"x\"}", FinalField.class).getName()).isEqualTo("x");
    }

    /**
     * {@code disable(EnumFeature.WRITE_ENUMS_USING_TO_STRING, EnumFeature.READ_ENUMS_USING_TO_STRING)}: an enum is
     * written and read by its name, whatever its {@code toString()}. No hub enum overrides it today.
     */
    @Test
    void anEnumIsWrittenAndReadByItsName() throws Exception {
        assertThat(mapper.writeValueAsString(Map.of("color", Color.RED))).isEqualTo("{\"color\":\"RED\"}");
        assertThat(mapper.readValue("{\"color\":\"RED\"}", Painted.class).color()).isEqualTo(Color.RED);
    }

    /**
     * A dead letter's payload is its source row through {@code valueToTree} ({@code ChunkExecutor}); a JDBC row
     * carries these:
     * <ul>
     *   <li>{@code enable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)}: a decimal loses its trailing zeros;</li>
     *   <li>{@code enable(DateTimeFeature.WRITE_UTC_AS_OFFSET)}: a timestamp ends in {@code +00:00};</li>
     *   <li>a {@code ToStringSerializer} for {@code java.sql.Date}: the date as {@code toString()} writes it, never a
     *       timestamp in the mapper's zone (on a JVM ahead of UTC, the day before).</li>
     * </ul>
     * What Hibernate then stores is {@code JsonColumnsIT}'s.
     */
    @Test
    void aJdbcRowThroughValueToTreeIsWrittenAsToday() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("price", new BigDecimal("12.50"));
        row.put("at", new Timestamp(1797755400500L));
        row.put("day", Date.valueOf("2026-12-20"));

        JsonNode tree = mapper.valueToTree(row);

        assertThat(tree.get("price").decimalValue()).as("12.50 without its trailing zero").isEqualTo(new BigDecimal("12.5"));
        assertThat(tree.get("at").asText()).isEqualTo("2026-12-20T08:30:00.500+00:00");
        assertThat(tree.get("day").asText()).isEqualTo("2026-12-20");
    }

    /** A {@code ToStringSerializer} for {@code Locale}: {@code fr_FR}, never {@code fr-FR}. No hub field is one today. */
    @Test
    void aLocaleIsWrittenByItsToString() throws Exception {
        assertThat(mapper.writeValueAsString(Map.of("locale", Locale.FRANCE))).isEqualTo("{\"locale\":\"fr_FR\"}");
    }

    /** {@code enable(MapperFeature.DEFAULT_VIEW_INCLUSION)}: a property without a view is in every view. No hub view today. */
    @Test
    void aPropertyWithoutAViewIsInEveryView() throws Exception {
        assertThat(mapper.writerWithView(Narrow.class).writeValueAsString(new Viewed()))
            .isEqualTo("{\"always\":\"a\",\"narrow\":\"n\"}");
    }

    /**
     * {@code StreamReadConstraints} on the factory, {@code maxNestingDepth(1000)} and {@code maxStringLength(20_000_000)}:
     * a request or a stored text nested 1000 deep reads, one deeper does not; a string past 20 million characters does
     * not either. The limits are read off the factory, which every parser of this mapper takes them from.
     */
    @Test
    void theReadLimitsAreTodays() throws Exception {
        StreamReadConstraints limits = mapper.getFactory().streamReadConstraints();
        assertThat(limits.getMaxNestingDepth()).isEqualTo(1000);
        assertThat(limits.getMaxStringLength()).isEqualTo(20_000_000);
        nested(1000);
        assertThatThrownBy(() -> nested(1001)).isInstanceOf(StreamConstraintsException.class);
    }

    private void nested(int depth) throws Exception {
        mapper.readTree("[".repeat(depth) + "]".repeat(depth));
    }

    static class Bean {
        public String zeta = "z";
        public int alpha = 1;
    }

    /** Its field is not named like the property, so only the getter can fill it, never the final field. */
    static class GetterOnly {
        private final List<String> list = new ArrayList<>();

        public List<String> getItems() {
            return list;
        }
    }

    static class FinalField {
        private final String name;

        FinalField() {
            name = null;
        }

        public String getName() {
            return name;
        }
    }

    enum Color {
        RED;

        @Override
        public String toString() {
            return "red!";
        }
    }

    record Painted(Color color) {}

    interface Narrow {}

    static class Viewed {
        public String always = "a";
        @JsonView(Narrow.class) public String narrow = "n";
    }
}

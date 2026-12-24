package io.lumnik.common.json;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.cfg.MapperBuilder;
import com.fasterxml.jackson.databind.json.JsonMapper;

/**
 * The reactor's named JSON mappers (#2498), for every module that builds one. Each one says, here, the defaults its
 * callers count on, so the move to Jackson 3, which changes several of them, is decided in this class rather than at
 * every site. The hub's {@code MappersTest} holds the rule: no other main source of the reactor builds a JSON mapper.
 * The mapper Quarkus injects is not one of these: Quarkus configures it.
 *
 * <p><b>A switch the Jackson 3 rewrite deletes is set once on a builder's chain, never reversed (#2613).</b>
 * {@code quarkus update} deletes an {@code enable}, {@code disable} or {@code configure} that sets one of twenty
 * switches to its Jackson 3 default ({@code MappersTest} lists them). A call that reversed a base's choice would be
 * deleted, and the base's choice would stay: a tolerant reader turned strict, the hub unable to start (measured on
 * #2593). So each listed switch is set once on a chain, by the base or by the builder, never both, and no other main
 * source sets one ({@code MappersTest} refuses it).
 */
public final class Mappers {

    private Mappers() {}

    /**
     * The mapper for text that is hashed, or stored and compared as text: a row hash, a definition's hash, a subject's
     * key, a fingerprint. That text must never move. Each site builds its own, and may add modules to it
     * ({@code RowHasher} adds java.time's).
     *
     * <p>Measured against Jackson 3.1.10, three things change in that text, and each keeps Jackson 2's form here:
     * <ul>
     *   <li>a date or a time ({@code java.sql}, {@code java.util}, and {@code java.time} where a module writes it) is
     *       a number or an array, never ISO text;</li>
     *   <li>a {@code Duration} is a number of seconds, never {@code PT1H};</li>
     *   <li>a bean's properties stay in the order Jackson finds them, never sorted by name.</li>
     * </ul>
     * A stored {@code _row_hash} holds dates and pgJDBC's beans (a {@code jsonb} or {@code interval} cell).
     * Everything else reads the same on both lines: strings, numbers, maps, lists, records, trees. The mapper also
     * reads back, as a tree, text it stored: Jackson 3's read changes concern typed reads and text after the value,
     * which a stored subject or fingerprint never has.
     */
    public static JsonMapper.Builder canonical() {
        return canonical(JsonMapper.builder());
    }

    /**
     * The mapper for the other text the hub writes: an event, a request, a prompt, an audit record. Today it writes as
     * {@link #canonical()} does. A form one of them should change is changed here, never in {@link #canonical()},
     * whose text is hashed.
     */
    public static JsonMapper.Builder writing() {
        return canonical();
    }

    /**
     * The mapper for a read: text into a type, a map or a tree. Measured against Jackson 3.1.10, three things change
     * in what such a read accepts, and each keeps Jackson 2's rule here:
     * <ul>
     *   <li>an unknown property is refused, never dropped in silence;</li>
     *   <li>a missing or {@code null} primitive reads as its default ({@code 0}, {@code false}), never a refusal;</li>
     *   <li>text after the value is ignored, never a refusal.</li>
     * </ul>
     * Everything else reads the same on both lines: coercions ({@code "12"} into an {@code int}), enums, duplicate
     * keys, large numbers, dates.
     *
     * <p>What it writes keeps {@link #canonical()}'s forms, so a site that reads back what it wrote (a cursor's keyset
     * value, a stored card) gets the same value, of the same type, on both lines.
     */
    public static JsonMapper.Builder reading() {
        return reading(JsonMapper.builder());
    }

    /** {@link #reading()}'s rules on another format's builder ({@code HubYaml} passes YAML's). */
    public static <M extends ObjectMapper, B extends MapperBuilder<M, B>> B reading(B builder) {
        return rules(builder)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /**
     * {@link #reading()}, an unknown property ignored: for what the hub stored and a later hub may add a field to, a
     * cursor or a schema card. Its reads must not fail on that field, and a primitive an older hub never wrote reads
     * as its default.
     */
    public static JsonMapper.Builder tolerant() {
        return tolerant(JsonMapper.builder());
    }

    /** {@link #tolerant()}'s rules on another format's builder ({@code HubYaml}'s lenient mapper passes YAML's). */
    public static <M extends ObjectMapper, B extends MapperBuilder<M, B>> B tolerant(B builder) {
        return rules(builder)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /**
     * As {@link #reading()} (an unknown property refused, a missing primitive its default), but text after the value
     * refused: for a text that must be one JSON value, whole, such as a JSON column's text or the proposal catalogue.
     */
    public static JsonMapper.Builder strict() {
        return rules(JsonMapper.builder())
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /**
     * What every reading builder shares: {@link #canonical()}'s forms, and a missing or {@code null} primitive read as
     * its default. It leaves the unknown-property and trailing-text switches alone: each builder sets them once.
     */
    private static <M extends ObjectMapper, B extends MapperBuilder<M, B>> B rules(B builder) {
        return canonical(builder).disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
    }

    private static <M extends ObjectMapper, B extends MapperBuilder<M, B>> B canonical(B builder) {
        return builder
            .enable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
            .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            // A tree, built or read, keeps Jackson 2's decimal: its trailing zeros dropped (12.50 is 12.5). Jackson 3
            // keeps them (measured on #2591, Jackson 3.1.9). A cursor's keyset value is such a tree (Cursors). A site
            // that wants the exact decimal disables it after: DecisionReading, PublishedPoints, VitalManifestParser.
            .enable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES);
    }
}

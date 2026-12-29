package io.lumnik.hub.connector.delivery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.json.Mappers;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.connector.mapping.Zones;
import io.lumnik.hub.json.JsonNodes;
import io.lumnik.hub.process.MessageTemplate;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * When a file connector's delivery is expected (#2274): every listed day at {@code by}, in {@code zone}. A deadline is
 * the local time on that day — a skipped local time moves forward, a repeated one is the first.
 *
 * <p>{@code message} is what a missed one says (#2361), without its padding; null for the English sentence. It is not
 * when a file is expected: outside the fingerprint, so rewording keeps an open streak, and outside {@link #whyNot}, so
 * words the apply door would refuse (a config written past it) say the English sentence and never stop the judgment.
 */
public record Expects(LocalTime by, ZoneId zone, EnumSet<DayOfWeek> on, String message) {

    private static final Pattern HH_MM = Pattern.compile("([01]\\d|2[0-3]):[0-5]\\d");
    private static final Map<String, DayOfWeek> DAYS = Map.of(
        "mon", DayOfWeek.MONDAY, "tue", DayOfWeek.TUESDAY, "wed", DayOfWeek.WEDNESDAY, "thu", DayOfWeek.THURSDAY,
        "fri", DayOfWeek.FRIDAY, "sat", DayOfWeek.SATURDAY, "sun", DayOfWeek.SUNDAY);
    private static final String EVERY = "every: only 'day' is understood";
    private static final String BY = "by: a time of day as HH:MM, for example \"07:00\"";
    private static final String ZONE = "zone: a time zone, for example Europe/Paris — leave it out for UTC";
    private static final String ON = "on: one or more days, each once, among mon, tue, wed, thu, fri, sat, sun";
    private static final String MESSAGE = "message: a sentence, not blank — leave it out for the English one";
    /** The names a declared {@code message} may use, as a manifest writes them: {@code {by}, {zone}, …}. */
    public static final String MESSAGE_NAMES =
        FreshnessDecision.PLACEHOLDERS.stream().map(p -> "{" + p + "}").collect(Collectors.joining(", "));

    /** The declared expectation; {@link IllegalArgumentException} with {@link #whyNot}'s words when it is not one. */
    public static Expects of(JsonNode expects) {
        List<String> why = whyNot(expects);
        if (!why.isEmpty()) throw new IllegalArgumentException(String.join("; ", why));
        EnumSet<DayOfWeek> on = EnumSet.allOf(DayOfWeek.class);
        if (!JsonNodes.absent(expects.get("on"))) {
            on = EnumSet.noneOf(DayOfWeek.class);
            for (JsonNode d : expects.get("on")) on.add(DAYS.get(d.asText()));
        }
        JsonNode message = expects.path("message");
        return new Expects(LocalTime.parse(expects.get("by").asText()), Zones.orUtc(expects.path("zone").asText(null)),
            on, whyNotMessage(message).isEmpty() ? message.asText().strip() : null);
    }

    /**
     * What is wrong with each declared key, in words; empty when the expectation is well formed. A {@code zone} or
     * {@code on} with no value is left out, as the apply door reads it ({@link JsonNodes#absent}): UTC, every day.
     */
    public static List<String> whyNot(JsonNode expects) {
        List<String> why = new ArrayList<>();
        whyNotEvery(expects.path("every")).ifPresent(why::add);
        whyNotBy(expects.path("by")).ifPresent(why::add);
        if (!JsonNodes.absent(expects.get("zone"))) whyNotZone(expects.get("zone")).ifPresent(why::add);
        if (!JsonNodes.absent(expects.get("on"))) whyNotOn(expects.get("on")).ifPresent(why::add);
        return why;
    }

    public static Optional<String> whyNotEvery(JsonNode every) {
        return "day".equals(every.asText(null)) && every.isTextual() ? Optional.empty() : Optional.of(EVERY);
    }

    public static Optional<String> whyNotZone(JsonNode zone) {
        return zone.asText("").isBlank() ? Optional.of(ZONE) : Zones.whyNot(zone.asText());
    }

    public static Optional<String> whyNotBy(JsonNode by) {
        return by.isTextual() && HH_MM.matcher(by.asText()).matches() ? Optional.empty() : Optional.of(BY);
    }

    public static Optional<String> whyNotOn(JsonNode on) {
        if (!on.isArray() || on.isEmpty()) return Optional.of(ON);
        EnumSet<DayOfWeek> seen = EnumSet.noneOf(DayOfWeek.class);
        for (JsonNode d : on) {
            DayOfWeek day = d.isTextual() ? DAYS.get(d.asText()) : null;
            if (day == null || !seen.add(day)) return Optional.of(ON);
        }
        return Optional.empty();
    }

    /** A sentence that says something, over the names the judgment knows only — the first other one named. */
    public static Optional<String> whyNotMessage(JsonNode message) {
        if (!JsonNodes.nonBlank(message)) return Optional.of(MESSAGE);
        return MessageTemplate.placeholders(message.asText()).stream()
            .filter(p -> !FreshnessDecision.PLACEHOLDERS.contains(p)).findFirst()
            .map(p -> "message: {" + p + "} is not one of " + MESSAGE_NAMES);
    }

    private static final ObjectMapper JSON = Mappers.reading().build();

    /**
     * The fingerprint of a stored {@code config.expects} value, null when there is none. A value that is not a
     * well-formed expectation (a raw config written past the validator) is fingerprinted by its text: a change of it is
     * still a change.
     */
    public static String fingerprintOf(Object stored) {
        if (stored == null) return null;
        JsonNode node = JSON.valueToTree(stored);
        return stored(node).map(Expects::fingerprint).orElse("malformed:" + node);
    }

    /** A stored {@code config.expects} (its map, or its JSON text); empty when there is none or it is not one. */
    public static Optional<Expects> stored(Object value) {
        if (value == null) return Optional.empty();
        JsonNode node;
        try {
            node = value instanceof String text ? JSON.readTree(text) : JSON.valueToTree(value);
        } catch (Exception e) {
            return Optional.empty();
        }
        return node != null && node.isObject() && whyNot(node).isEmpty() ? Optional.of(of(node)) : Optional.empty();
    }

    /** SHA-256 of the canonical form, defaults filled: two declarations that mean the same have the same one. */
    public String fingerprint() {
        return AuditRecorder.sha256("every=day;by=" + by + ";zone=" + zone.normalized().getId() + ";on="
            + String.join(",", dayNames()));
    }

    /** The listed days as a manifest writes them, monday first. */
    public List<String> dayNames() {
        return on.stream().map(d -> d.name().substring(0, 3).toLowerCase(Locale.ROOT)).toList();
    }

    /** The day of {@code t} in the expectation's zone. */
    LocalDate dayOf(Instant t) {
        return LocalDate.ofInstant(t, zone);
    }

    /** The first deadline strictly after {@code t}. */
    public Instant firstDeadlineAfter(Instant t) {
        LocalDate day = dayOf(t).minusDays(1);
        while (true) {
            Instant d = deadlineOn(day);
            if (d != null && d.isAfter(t)) return d;
            day = day.plusDays(1);
        }
    }

    /** The last deadline at or before {@code t}. */
    public Instant lastDeadlineAtOrBefore(Instant t) {
        LocalDate day = dayOf(t).plusDays(1);
        while (true) {
            Instant d = deadlineOn(day);
            if (d != null && !d.isAfter(t)) return d;
            day = day.minusDays(1);
        }
    }

    /** The listed deadline before {@code deadline}. */
    public Instant previousDeadline(Instant deadline) {
        return lastDeadlineAtOrBefore(deadline.minusNanos(1));
    }

    /** The deadline of {@code day}, null when the day is not listed. */
    private Instant deadlineOn(LocalDate day) {
        return on.contains(day.getDayOfWeek()) ? ZonedDateTime.of(day, by, zone).toInstant() : null;
    }
}

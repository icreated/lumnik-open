package io.lumnik.hub.connector.delivery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.connector.mapping.Zones;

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

/**
 * When a file connector's delivery is expected (#2274): every listed day at {@code by}, in {@code zone}. A deadline is
 * the local time on that day — a skipped local time moves forward, a repeated one is the first.
 */
public record Expects(LocalTime by, ZoneId zone, EnumSet<DayOfWeek> on) {

    private static final Pattern HH_MM = Pattern.compile("([01]\\d|2[0-3]):[0-5]\\d");
    private static final Map<String, DayOfWeek> DAYS = Map.of(
        "mon", DayOfWeek.MONDAY, "tue", DayOfWeek.TUESDAY, "wed", DayOfWeek.WEDNESDAY, "thu", DayOfWeek.THURSDAY,
        "fri", DayOfWeek.FRIDAY, "sat", DayOfWeek.SATURDAY, "sun", DayOfWeek.SUNDAY);
    private static final String EVERY = "every: only 'day' is understood";
    private static final String BY = "by: a time of day as HH:MM, for example \"07:00\"";
    private static final String ZONE = "zone: a time zone, for example Europe/Paris — leave it out for UTC";
    private static final String ON = "on: one or more days, each once, among mon, tue, wed, thu, fri, sat, sun";

    /** The declared expectation; {@link IllegalArgumentException} with {@link #whyNot}'s words when it is not one. */
    public static Expects of(JsonNode expects) {
        List<String> why = whyNot(expects);
        if (!why.isEmpty()) throw new IllegalArgumentException(String.join("; ", why));
        EnumSet<DayOfWeek> on = EnumSet.allOf(DayOfWeek.class);
        if (expects.has("on")) {
            on = EnumSet.noneOf(DayOfWeek.class);
            for (JsonNode d : expects.get("on")) on.add(DAYS.get(d.asText()));
        }
        return new Expects(LocalTime.parse(expects.get("by").asText()), Zones.orUtc(expects.path("zone").asText(null)),
            on);
    }

    /** What is wrong with each declared key, in words; empty when the expectation is well formed. */
    public static List<String> whyNot(JsonNode expects) {
        List<String> why = new ArrayList<>();
        whyNotEvery(expects.path("every")).ifPresent(why::add);
        whyNotBy(expects.path("by")).ifPresent(why::add);
        if (expects.has("zone")) whyNotZone(expects.get("zone")).ifPresent(why::add);
        if (expects.has("on")) whyNotOn(expects.get("on")).ifPresent(why::add);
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

    private static final ObjectMapper JSON = new ObjectMapper();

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

    /** The first deadline strictly after {@code t}. */
    public Instant firstDeadlineAfter(Instant t) {
        LocalDate day = LocalDate.ofInstant(t, zone).minusDays(1);
        while (true) {
            Instant d = deadlineOn(day);
            if (d != null && d.isAfter(t)) return d;
            day = day.plusDays(1);
        }
    }

    /** The last deadline at or before {@code t}. */
    public Instant lastDeadlineAtOrBefore(Instant t) {
        LocalDate day = LocalDate.ofInstant(t, zone).plusDays(1);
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

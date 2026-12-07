package io.lumnik.hub.connector.delivery;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.connector.delivery.DeliveryReplay.Opened;
import io.lumnik.hub.connector.mapping.Zones;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a missed delivery says (#2274): a sentence in the expectation's own zone, and a bounded evidence — the proof run
 * only, never the runs after it, so a source dead for months does not grow its decision.
 */
final class FreshnessDecision {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private FreshnessDecision() {}

    static String eventType(String connector) {
        return "decision.freshness." + connector;
    }

    static String dedupKey(String connector, String endpoint, Instant streakSince) {
        return "freshness:" + connector + ":" + endpoint + ":" + streakSince.toEpochMilli();
    }

    /** {@code lastFile}: the newest file a run read to its end at or before the deadline, null when none (#2281). */
    static String message(Expects e, Opened o, Instant lastFile) {
        String last = lastFile == null ? "none read" : MINUTE.format(lastFile.atZone(e.zone()));
        return "the file expected by " + e.by() + " (" + Zones.name(e.zone()) + ") on "
            + DAY.format(o.occurrence().atZone(e.zone())) + " did not come; last file: " + last;
    }

    static String payload(Expects e, String connector, String endpoint, Opened o, Instant lastFile) {
        Map<String, Object> expects = new LinkedHashMap<>();
        expects.put("every", "day");
        expects.put("by", e.by().toString());
        expects.put("zone", Zones.name(e.zone()));
        expects.put("on", e.dayNames());

        Map<String, Object> proof = new LinkedHashMap<>();
        proof.put("run", o.proof().ref().id().toString());
        proof.put("started", o.proof().ref().startedAt().toString());
        proof.put("ended", o.proof().endedAt().toString());
        proof.put("files_unchanged", o.proof().filesUnchanged());

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("expects", expects);
        evidence.put("occurrence", o.occurrence().toString());
        evidence.put("window", List.of(o.floor().toString(), o.occurrence().toString()));
        // the newest file read at or before the deadline, credited or not: what "last file" means to a reader (#2281)
        evidence.put("last_file", lastFile == null ? null : lastFile.toString());
        evidence.put("proof", proof);

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("message", message(e, o, lastFile));
        p.put("connector", connector);
        p.put("endpoint", endpoint);
        p.put("evidence", evidence);
        try {
            return JSON.writeValueAsString(p);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("FreshnessDecision.payload", ex);
        }
    }
}

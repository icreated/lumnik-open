package io.lumnik.hub.process.watch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.json.Mappers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * One group a watch observes (#2211, spec §9): the metric's keys in their declared order, each with the text value
 * the point holds, or {@code null}. {@code canonical} is that object as compact JSON; {@code digest} its SHA-256 in
 * lowercase hex, the subject row's key, bounded whatever the keys hold. Both are part of what a stored row means: a
 * change to either would make every subject inside enter again.
 */
public record WatchSubject(String canonical, String digest) {

    private static final ObjectMapper JSON = Mappers.canonical().build();

    /**
     * {@code point} holds every key as the published text {@code core.metric_point.group_key} holds, never a typed
     * value: a driver's rendering of a date or a number would change a subject's identity with its SQL type. Its
     * other columns are ignored.
     */
    public static WatchSubject of(List<String> keys, Map<String, ?> point) {
        ObjectNode subject = JSON.createObjectNode();
        for (String key : keys) {
            if (!point.containsKey(key)) throw new IllegalArgumentException("the point has no key " + key);
            Object value = point.get(key);
            if (value != null && !(value instanceof String))
                throw new IllegalArgumentException("the key " + key + " is not the published text of the group");
            subject.put(key, (String) value);
        }
        String canonical;
        try {
            canonical = JSON.writeValueAsString(subject);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a subject could not be written", e);   // never for strings
        }
        return new WatchSubject(canonical, digest(canonical));
    }

    private static String digest(String canonical) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);   // never on a JRE
        }
    }
}

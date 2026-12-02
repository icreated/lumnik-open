package io.lumnik.hub.event;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EventOutboxRowTest {

    private static final Map<String, Object> P = Map.of("k", "v");

    @Test
    void ofFullRejectsNullForEveryNotNullColumn() {
        assertThrows(NullPointerException.class, () ->
            EventOutboxRow.ofFull(null, null, "t", "system", null, null, P, null, Instant.now()),
            "tenantId is NOT NULL");
        assertThrows(NullPointerException.class, () ->
            EventOutboxRow.ofFull(1L, null, null, "system", null, null, P, null, Instant.now()),
            "eventType is NOT NULL");
        assertThrows(NullPointerException.class, () ->
            EventOutboxRow.ofFull(1L, null, "t", null, null, null, P, null, Instant.now()),
            "source is NOT NULL");
        assertThrows(NullPointerException.class, () ->
            EventOutboxRow.ofFull(1L, null, "t", "system", null, null, null, null, Instant.now()),
            "payload is NOT NULL");
        assertThrows(NullPointerException.class, () ->
            EventOutboxRow.ofFull(1L, null, "t", "system", null, null, P, null, null),
            "occurred_at is NOT NULL");
    }

    @Test
    void ofFullAllowsTheNullableColumns() {
        Instant when = Instant.now();
        EventOutboxRow r = EventOutboxRow.ofFull(1L, null, "t", "src", null, null, P, null, when);
        assertNull(r.getOrgId());
        assertNull(r.getEntity());
        assertNull(r.getEntityKey());
        assertNull(r.getDedupKey());
        assertEquals("src", r.getSource());
        assertEquals(when, r.getOccurredAt());
        assertNotNull(r.getCreatedAt());
    }

    @Test
    void ofDefaultsSourceToSystemAndStampsOccurredAt() {
        EventOutboxRow r = EventOutboxRow.of(1L, "t", P);
        assertEquals("system", r.getSource());
        assertNotNull(r.getOccurredAt());
        assertEquals(1L, r.getTenantId());
    }

    /** #2232: a replayed dead letter reaches the Workflow entries with its whole position and its carried values. */
    @Test
    void aDeadLetterKeepsItsPositionAndCarriedValues() {
        EventOutboxRow r = EventOutboxRow.restored(Map.ofEntries(Map.entry("id", 812345), Map.entry("tenant_id", 1),
            Map.entry("xact_id", 9001), Map.entry("event_type", RowEventGate.DATA_ROW_CHANGED),
            Map.entry("source", "ingest"), Map.entry("entity", "connector.t_loading"), Map.entry("entity_key", "h"),
            Map.entry("payload", Map.of()), Map.entry("carried", Map.of("status", "READY")),
            Map.entry("occurred_at", "2026-11-30T00:00:00+00:00"), Map.entry("created_at", "2026-11-30T00:00:00+00:00")));
        assertEquals(812345L, r.getId());
        assertEquals(9001L, r.getXactId());
        assertEquals(Map.of("status", "READY"), r.getCarried());
    }

    @Test
    void aLetterFromBeforeTheCarriedColumnHasNone() {
        EventOutboxRow r = EventOutboxRow.restored(Map.of("id", 7, "tenant_id", 1, "event_type", "x.y",
            "source", "s", "payload", Map.of(), "occurred_at", "2026-11-30T00:00:00+00:00",
            "created_at", "2026-11-30T00:00:00+00:00"));
        assertNull(r.getCarried());
        assertNull(r.getXactId());
    }
}

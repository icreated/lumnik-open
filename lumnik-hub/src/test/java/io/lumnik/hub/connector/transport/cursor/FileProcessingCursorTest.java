package io.lumnik.hub.connector.transport.cursor;

import io.lumnik.hub.connector.transport.FileDescriptor;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class FileProcessingCursorTest {

    @Test
    void serialize_and_parse_round_trip() {
        var cursor = new FileProcessingCursor(
            Instant.parse("2026-05-25T14:00:00Z"),
            List.of(
                new FileProcessingCursor.Entry("/a.csv", 100L, "etag1"),
                new FileProcessingCursor.Entry("/b.csv", 200L, null)
            )
        );
        String json = FileProcessingCursor.toJson(cursor);
        FileProcessingCursor parsed = FileProcessingCursor.fromJson(json);

        assertEquals(cursor.watermark(), parsed.watermark());
        assertEquals(2, parsed.lastBatch().size());
        assertEquals("/a.csv", parsed.lastBatch().get(0).path());
        assertEquals(100L, parsed.lastBatch().get(0).size());
        assertEquals("etag1", parsed.lastBatch().get(0).etag());
    }

    /**
     * #2613: the stored cursor keeps its watermark as ISO text, the shape {@code fromJson} reads with
     * {@code Instant.parse}. The Jackson 3 rewrite deletes the switch that wrote it so when a base set the opposite:
     * measured, a number was stored. {@code fromJson} cannot read it and returns the empty cursor, so the connector's
     * next run reads every file of its source again, with no error.
     */
    @Test
    void the_watermark_is_stored_as_iso_text() {
        var cursor = new FileProcessingCursor(Instant.parse("2026-05-25T14:00:00.250Z"),
            List.of(new FileProcessingCursor.Entry("/a.csv", 100L, null)));
        assertEquals("{\"watermark\":\"2026-05-25T14:00:00.250Z\","
            + "\"lastBatch\":[{\"path\":\"/a.csv\",\"size\":100}]}", FileProcessingCursor.toJson(cursor));
    }

    @Test
    void empty_or_legacy_cursor_returns_default() {
        var legacy = FileProcessingCursor.fromJson("{\"value\":\"old-cursor\"}");
        assertEquals(Instant.EPOCH, legacy.watermark());
        assertTrue(legacy.lastBatch().isEmpty());

        var nullCursor = FileProcessingCursor.fromJson(null);
        assertEquals(Instant.EPOCH, nullCursor.watermark());

        var blank = FileProcessingCursor.fromJson("");
        assertEquals(Instant.EPOCH, blank.watermark());
    }

    @Test
    void dedupes_files_already_in_lastBatch() {
        var cursor = new FileProcessingCursor(
            Instant.parse("2026-05-25T14:00:00Z"),
            List.of(new FileProcessingCursor.Entry("/already.csv", 100L, "e1"))
        );
        var fresh = new FileDescriptor("/fresh.csv", 200L, Instant.now(), null);
        // The batch is the files of the watermark second: the one read there is the duplicate.
        var dup   = new FileDescriptor("/already.csv", 100L, cursor.watermark(), "e1");

        assertFalse(cursor.alreadyProcessed(fresh));
        assertTrue(cursor.alreadyProcessed(dup));
    }

    // #1381: an sftp file carries no etag — a rewrite with the same name and size is told apart by its mtime,
    // through the one "same bytes" rule (FileDescriptor.sameVersion), as the local path does (#1371).
    @Test
    void a_rewrite_with_the_same_name_and_size_but_a_newer_mtime_is_not_already_processed() {
        Instant read = Instant.parse("2026-10-22T16:35:44Z");
        var cursor = new FileProcessingCursor(read, List.of(new FileProcessingCursor.Entry("/out/livraisons.csv", 62L, null)));

        assertFalse(cursor.alreadyProcessed(new FileDescriptor("/out/livraisons.csv", 62L, read.plusSeconds(26), null)));
        assertTrue(cursor.alreadyProcessed(new FileDescriptor("/out/livraisons.csv", 62L, read, null)));
    }
}

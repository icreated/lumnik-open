package io.lumnik.hub.process;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.process.watch.ConditionText;
import io.lumnik.hub.view.ColumnKind;
import io.lumnik.hub.view.ViewFilter;

import java.util.List;

/**
 * What a row Process's baseline was taken under (#2287): its table and its condition, each filter written as
 * {@link ConditionText} writes it — by the real kind of its column in the scope's card — and sorted. A re-apply whose
 * fingerprint differs takes a new baseline; one that only changes the message, the type, the key or the fields keeps
 * what was observed. Compact JSON, compared as text.
 */
final class RowWatchFingerprint {

    private static final ObjectMapper JSON = new ObjectMapper();

    private RowWatchFingerprint() {}

    /** @param table the card's table the Process listens on: what tells a number column from a text one */
    static String of(String onTable, List<ViewFilter> when, SchemaCard.Table table) {
        ObjectNode doc = JSON.createObjectNode();
        doc.put("table", onTable);
        when.stream().map(f -> ConditionText.written(f, number(table, f.column()))).sorted()
            .forEach(doc.putArray("condition")::add);
        try {
            return JSON.writeValueAsString(doc);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a fingerprint could not be written", e);   // never for a tree
        }
    }

    private static boolean number(SchemaCard.Table table, String column) {
        return table.columns().stream().filter(c -> c.name().equals(column)).findFirst()
            .map(c -> ColumnKind.ofType(c.pgType()).number()).orElse(false);
    }
}

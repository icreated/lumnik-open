package io.lumnik.hub.process;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.json.Mappers;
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

    private static final ObjectMapper JSON = Mappers.canonical().build();

    private RowWatchFingerprint() {}

    /** @param table the card's table the Process listens on: what tells a number column from a text one */
    static String of(String onTable, List<ViewFilter> when, SchemaCard.Table table) {
        return of(onTable, when, table, false);
    }

    /**
     * The same, for a Process that holds its condition for a duration or not (#2435): adding or removing a hold
     * reads the subjects anew — a subject left holding by the other rule is not kept. Written only when held, so every
     * fingerprint taken before it stays the same; the duration itself is not in it: a new one counts from the same start.
     */
    static String of(String onTable, List<ViewFilter> when, SchemaCard.Table table, boolean held) {
        ObjectNode doc = JSON.createObjectNode();
        doc.put("table", onTable);
        condition(doc, when, table);
        if (held) doc.put("hold", true);
        return written(doc);
    }

    /**
     * A table of bands (#2301): each band's name and its lines, the bands in declared order, then the default's name.
     * Renaming a band or the default, or reordering the bands, changes it: the default's name is a state's, as a
     * band's is. The descent, the messages and the fields are not in it.
     */
    static String of(String onTable, List<String> names, List<List<ViewFilter>> lines, String otherwise,
                     SchemaCard.Table table) {
        ObjectNode doc = JSON.createObjectNode();
        doc.put("table", onTable);
        ArrayNode bands = doc.putArray("bands");
        for (int i = 0; i < names.size(); i++)
            condition(bands.addObject().put("name", names.get(i)), lines.get(i), table);
        doc.put("default", otherwise);
        return written(doc);
    }

    /** The lines as {@link ConditionText} writes them, sorted, under {@code condition}. */
    private static void condition(ObjectNode doc, List<ViewFilter> when, SchemaCard.Table table) {
        when.stream().map(f -> ConditionText.written(f, number(table, f.column()))).sorted()
            .forEach(doc.putArray("condition")::add);
    }

    private static String written(ObjectNode doc) {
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

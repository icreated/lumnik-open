package io.lumnik.hub.connector.rest.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.hub.audit.CanonicalHash;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.pagination.JsonPathExtractor;
import io.lumnik.hub.connector.rest.pagination.PagesRead;
import io.lumnik.hub.connector.rest.pagination.PaginationStrategy;
import io.lumnik.hub.connector.rest.pagination.PaginationSupport;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * What a read's pages have shown so far, to judge one where {@code response_path} reads no list (#2834). It is the last
 * one, many sources drop the key there (#1806), unless the source had announced it, or it carries a field no page before
 * had: it is then an error answered in HTTP 200, and refused.
 *
 * @param fields    the fields the pages carried beside their rows, by dotted path, hashed: a key may be data
 * @param announced the last page said that another one follows
 * @param read      how many rows, and which pages, they were
 * @param tail      the last page beside the others, for a read that goes on past a short one
 */
record PagesSoFar(Set<String> fields, boolean announced, PagesRead read, Tail tail) {

    static PagesSoFar none(boolean filtered) {
        return new PagesSoFar(Set.of(), false, PagesRead.none(filtered), Tail.NONE);
    }

    /**
     * The last page, asked for a number of rows. After a short one the next request starts at the rows answered: a source that
     * leaves rows out of the page it has cut then answers some of them again, always the page before's.
     *
     * @param last    how many rows it held
     * @param isShort fewer than asked, and some
     * @param largest how many the largest page held
     * @param twice   how many rows came a second time
     * @param rows    its rows, hashed, once a page was short
     * @param past    how many rows further it was asked for, since it came again
     */
    record Tail(int last, boolean isShort, int largest, long twice, Set<String> rows, int past) {

        static final Tail NONE = new Tail(0, false, 0, 0, Set.of(), 0);

        /** @param key the path of a row's key, null when there is none: the whole row then is */
        Tail and(List<?> page, int asked, boolean shortBefore, String key) {
            if (asked == 0) return this;
            boolean shortNow = !page.isEmpty() && page.size() < asked;
            if (!shortNow && !shortBefore) return new Tail(page.size(), false, Math.max(largest, page.size()), 0, Set.of(), 0);
            Set<String> held = new LinkedHashSet<>();
            long again = 0;
            for (Object row : page) {
                Object id = key == null ? null : JsonPathExtractor.readParsed(row, key);
                String hash = CanonicalHash.of(id == null ? row : id).substring(0, 16);
                if (rows.contains(hash)) again++;
                held.add(hash);
            }
            return new Tail(page.size(), shortNow, Math.max(largest, page.size()), twice + again, held, 0);
        }
    }

    /** Deep enough for a SOAP envelope's operation and its result. */
    private static final int DEPTH = 5;
    /** An object with more fields than this is keyed by data (counts per brand), not by an envelope's names. */
    private static final int WIDE = 50;
    /** As many over the pages are data too, other keys on each: kept no further, and nothing is told by a new one. */
    private static final int MANY = 200;
    /** Refusals of an offset, not of the caller. */
    private static final Set<Integer> PAST_THE_END = Set.of(400, 404, 416);

    /**
     * With one more page, refused when it is not one.
     *
     * @param named     the endpoint, as a refusal names it
     * @param page      the rows read off {@code body}, empty for none
     * @param asked     how many were ({@link PaginationStrategy#asked})
     * @param announces whether this page says that another one follows
     * @param xml       {@code body} was written in XML, which has no empty list
     * @param key       the path of a row's key, null when there is none
     */
    PagesSoFar and(String named, JsonNode body, String responsePath, List<?> page, int asked, boolean announces, boolean xml,
                   String key) {
        if (page.isEmpty() && PaginationSupport.optional(responsePath) != null) {
            Object list = JsonPathExtractor.read(body, responsePath);
            if (list != null && !(list instanceof List<?>) && !holdsNothing(list)) {
                throw new ConnectorException(named + ": " + PaginationSupport.notAList(list));
            }
            if (!(list instanceof List<?>) && !(xml && emptyElement(body, responsePath))) refuseAnError(named, body);
        }
        Set<String> seen = new TreeSet<>(fields);
        for (String field : fieldsOf(body)) if (seen.size() < MANY) seen.add(hashed(field));
        return new PagesSoFar(seen, announces, read.and(page.size(), asked), tail.and(page, asked, read.shortPage(), key));
    }

    /**
     * The source answered HTTP {@code status} to the page after this read: past its last row, some refuse the offset. The last
     * page must look like a tail, shorter than the others: a source that caps the size makes every page short, and refuses an
     * offset past its window too. Unless every row it declares is read.
     *
     * @param declared how many rows the source says it has, null when it does not say, or not twice the same
     */
    boolean endsOn(int status, Long declared) {
        return tail.isShort() && !announced && PAST_THE_END.contains(status)
            && (read.rows() == tail.last() || looksLikeATail() || holdsAll(declared));
    }

    /**
     * {@code page} is the tail again: the source rounds the offset down to a page, or hides the rows that were new. The first
     * page again, or one as large as the others, says that the offset does not reach the source, or that it both rounds the
     * offset and caps the size, and has rows at no offset: the reader refuses it, unless every row it declares is read.
     */
    boolean bringsTheTailAgain(String lastPage, List<?> page, Long declared) {
        return tail.isShort() && (looksLikeATail() || holdsAll(declared)) && !page.isEmpty() && CanonicalHash.of(page).equals(lastPage);
    }

    /**
     * Whether rows may lie behind the tail that came again: a source that hides rows once it has cut the page answers the same
     * ones as long as only hidden ones come in. Asked for as many rows further as the largest page held, there are none.
     */
    boolean mayGoOn(Long declared) {
        return tail.past() < tail.largest() && !holdsAll(declared);
    }

    /** With the tail asked for again, after the rows it held: the size of a page is the source's, not the one asked. */
    PagesSoFar askedFurther() {
        return new PagesSoFar(fields, announced, read,
            new Tail(tail.last(), tail.isShort(), tail.largest(), tail.twice(), tail.rows(), tail.past() + tail.last()));
    }

    private boolean looksLikeATail() {
        return tail.last() < tail.largest();
    }

    /** A filtering read holds part of the list, whose size says nothing of it. */
    private boolean holdsAll(Long declared) {
        return declared != null && !read.filtered() && read.rows() - tail.twice() == declared;
    }

    /** What some write for a list with no row: {@code {}}, an empty text, {@code false}. Judged like a list left out. */
    private static boolean holdsNothing(Object list) {
        return list instanceof Map<?, ?> map && map.isEmpty()
            || list instanceof String text && text.isBlank() || Boolean.FALSE.equals(list);
    }

    /**
     * The element that holds the rows, in XML, with none: a text, {@code <products/>}, or its attributes, each a value that a
     * page before had.
     */
    private boolean emptyElement(JsonNode body, String responsePath) {
        int row = responsePath.lastIndexOf('.');
        if (row < 1) return false;
        String at = responsePath.substring(0, row);
        Object holder = JsonPathExtractor.read(body, at);
        String under = at.length() > 2 ? at.substring(2) + "." : "";
        return holder instanceof String text && text.isBlank()
            || holder instanceof Map<?, ?> attributes && !attributes.isEmpty() && attributes.entrySet().stream().allMatch(a ->
                !(a.getValue() instanceof Map) && !(a.getValue() instanceof List) && fields.contains(hashed(under + a.getKey())));
    }

    private void refuseAnError(String named, JsonNode body) {
        if (announced) {
            throw new ConnectorException(named + ": the source announced one more page, and answered it with no list where"
                + " pagination.response_path reads — refusing to report a partial extract as a complete one");
        }
        Set<String> unknown = fieldsOf(body);
        // a page past the first may name the one before it: the first had none to name
        unknown.removeIf(field -> fields.contains(hashed(field))
            || field.substring(field.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT).contains("prev"));
        if (fields.size() < MANY && !unknown.isEmpty()) {
            String field = unknown.iterator().next();
            String top = field.split("\\.", 2)[0];   // what is under it may be data
            throw new ConnectorException(named + ": a page after the first holds no list where pagination.response_path reads,"
                + " and a field no page had" + (top.equals(field) ? ": " : ", under ") + top + " — it looks like an error answered"
                + " in HTTP 200; refusing to report a partial extract as a complete one (if it is the source's last page, declare"
                + " what says so: has_more_path or total_path)");
        }
    }

    private static String hashed(String field) {
        return CanonicalHash.of(field).substring(0, 12);
    }

    private static Set<String> fieldsOf(JsonNode body) {
        Set<String> found = new TreeSet<>();
        fields(body, "", DEPTH, found);
        return found;
    }

    /** The fields of {@code node} that hold something, and those of its objects; an object keyed by data is one field. */
    private static void fields(JsonNode node, String under, int depth, Set<String> into) {
        node.fields().forEachRemaining(field -> {
            JsonNode value = field.getValue();
            if (value.isNull()) return;
            into.add(under + field.getKey());   // an object too: XML writes an emptied one as a text, <products/>
            if (value.isObject() && depth > 1 && value.size() <= WIDE) fields(value, under + field.getKey() + ".", depth - 1, into);
        });
    }
}

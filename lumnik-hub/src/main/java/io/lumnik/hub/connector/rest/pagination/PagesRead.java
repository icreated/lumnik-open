package io.lumnik.hub.connector.rest.pagination;

/**
 * What a read has behind it when it asks for its next page: a count the page itself does not tell (#2834).
 *
 * @param rows       the rows of the pages so far, as answered
 * @param shortPage  one of them held fewer rows than asked, and was not empty: the source caps the size, or leaves rows out
 *                   of a page it has cut. Its rows may then come twice, and their count reaches a total too early
 * @param emptyInARow how many empty pages came last
 * @param filtered   the read asks for what changed only: the source's total and page count may be the whole list's
 */
public record PagesRead(long rows, boolean shortPage, int emptyInARow, boolean filtered) {

    public static PagesRead none(boolean filtered) {
        return new PagesRead(0, false, 0, filtered);
    }

    /** With a page of {@code items} rows, of the {@code asked} ones; 0 when the read asks for no number. */
    public PagesRead and(int items, int asked) {
        return new PagesRead(rows + items, shortPage || items > 0 && items < asked, items == 0 ? emptyInARow + 1 : 0, filtered);
    }
}

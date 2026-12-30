package io.lumnik.hub.connector.rest.pagination;

import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.RestResponse;

import java.util.List;
import java.util.Map;

public interface PaginationStrategy {
    /** First request; {@code incremental} is the opaque incremental hint (e.g. a watermark), or null. */
    RestRequest first(EndpointConfig cfg, Object incremental);

    /** Returns next request, or null when there are no more pages. */
    RestRequest next(RestResponse resp, RestRequest current);

    /** {@link #next}, for a reader that says what came {@code before} this page. */
    default RestRequest next(RestResponse resp, RestRequest current, PagesRead before) {
        return next(resp, current);
    }

    /**
     * Whether the source itself announces the page {@link #next} asks for: by a flag, or by a page count or a row count not
     * reached yet. A bare next link or cursor announces none: many sources hand one past their last row.
     */
    default boolean announcesNext(RestResponse resp, PagesRead before) {
        return false;
    }

    /**
     * The request {@code rows} further than {@code current}, whose answer held that many, none of them new: null when
     * {@code current} names a page, not a row.
     */
    default RestRequest beyond(RestRequest current, int rows) {
        return null;
    }

    /** How many rows each page is asked for, when the read then goes on past a shorter one; 0 otherwise. */
    default int asked() {
        return 0;
    }

    /** What a pre-flight adds to a first page it read; empty for nothing. */
    default String firstPageNote(RestResponse resp) {
        return "";
    }

    /** Extracts the data rows from the response body. */
    List<Map<String, Object>> items(RestResponse resp);
}

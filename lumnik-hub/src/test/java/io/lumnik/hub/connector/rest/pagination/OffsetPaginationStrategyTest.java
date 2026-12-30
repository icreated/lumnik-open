package io.lumnik.hub.connector.rest.pagination;
import io.lumnik.hub.connector.rest.*;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class OffsetPaginationStrategyTest {
    OffsetPaginationStrategy s = new OffsetPaginationStrategy(Map.of(
        "offset_param", "offset", "limit_param", "limit", "limit", "10", "response_path", "$.items"));
    @Test void increments_offset() {
        RestRequest first = s.first(null, null);
        assertEquals("0", first.queryParams().get("offset"));
        RestResponse r = RestResponse.of(200, Map.of(),
            "{\"items\":[{},{},{},{},{},{},{},{},{},{}]}");
        RestRequest next = s.next(r, first);
        assertEquals("10", next.queryParams().get("offset"));
    }
    /** #2834: a short page is a limit the source caps, or a row left out; the next one starts after the rows answered. */
    @Test void a_short_page_asks_on_from_the_rows_answered() {
        RestRequest req = RestRequest.get("https://x").withQuery("offset", "20");
        RestResponse r = RestResponse.of(200, Map.of(), "{\"items\":[{},{}]}");
        assertEquals("22", s.next(r, req).queryParams().get("offset"));
    }

    @Test void stops_on_an_empty_page() {
        RestRequest req = RestRequest.get("https://x").withQuery("offset", "20");
        assertNull(s.next(RestResponse.of(200, Map.of(), "{\"items\":[]}"), req));
    }

    @Test void says_that_a_first_page_is_shorter_than_the_limit() {
        assertEquals("2 items for a limit of 10: the source has no more, or it caps the limit — a run asks on until an empty page",
            s.firstPageNote(RestResponse.of(200, Map.of(), "{\"items\":[{},{}]}")));
        assertEquals("", s.firstPageNote(RestResponse.of(200, Map.of(), "{\"items\":[]}")));
    }

    /** #1754: PrestaShop's Webservice pages with one parameter carrying both, limit=offset,count — named twice, written once. */
    OffsetPaginationStrategy oneParam = new OffsetPaginationStrategy(Map.of(
        "offset_param", "limit", "limit_param", "limit", "limit", "50", "response_path", "$.products"));

    private static RestResponse rows(int n) {
        return RestResponse.of(200, Map.of(), "{\"products\":[" + String.join(",", Collections.nCopies(n, "{}")) + "]}");
    }

    @Test void one_parameter_named_twice_carries_offset_and_count() {
        RestRequest first = oneParam.first(new EndpointConfig("https://shop.test/api", "GET", "/products", Map.of()), null);
        assertEquals(Map.of("limit", "0,50"), first.queryParams());
        RestRequest second = oneParam.next(rows(50), first);
        assertEquals(Map.of("limit", "50,50"), second.queryParams());
        assertEquals(Map.of("limit", "100,50"), oneParam.next(rows(50), second).queryParams());
    }

    @Test void one_parameter_asks_on_after_a_short_page() {
        RestRequest first = RestRequest.get("https://shop.test/api/products").withQuery("limit", "0,50");
        assertEquals("19,50", oneParam.next(rows(19), first).queryParams().get("limit"));
        assertNull(oneParam.next(rows(0), first));
    }
}

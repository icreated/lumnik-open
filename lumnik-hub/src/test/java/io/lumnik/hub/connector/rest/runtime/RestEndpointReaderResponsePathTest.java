package io.lumnik.hub.connector.rest.runtime;

import io.lumnik.hub.testsupport.TestOutbound;import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.api.types.SyncMode;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.RestHttpClient;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.RestResponse;
import io.lumnik.hub.connector.rest.pagination.PaginationFactory;
import io.lumnik.hub.connector.rest.pagination.PaginationStrategy;
import io.lumnik.hub.connector.rest.reliability.RateLimiterRegistry;
import io.lumnik.hub.connector.runtime.OwnedRunScope;
import io.lumnik.hub.connector.rest.soap.SoapPaginationStrategy;
import io.lumnik.hub.connector.secret.SecretRefs;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1806: {@code response_path} says where the rows are. A path that reads nothing used to read as an empty
 * page — a preset applied to an API that spells the field {@code content} instead of {@code items} ended
 * Completed with zero rows. On the first page a missing path, or one that is not a list, fails the run; a
 * list that is really empty stays a success.
 */
class RestEndpointReaderResponsePathTest {

    /** Answers the queued bodies in order. */
    static final class QueuedHttp extends RestHttpClient {
        QueuedHttp() { super(TestOutbound.ADDRESSES); }
        final Deque<String> bodies = new ArrayDeque<>();

        final List<String> offsets = new ArrayList<>();
        /** Answers by offset instead, when there is one. */
        IntFunction<String> source;

        @Override public RestResponse execute(RestRequest req) {
            offsets.add(req.queryParams().get("offset"));
            if (source != null) return RestResponse.of(200, Map.of(), source.apply(Integer.parseInt(req.queryParams().get("offset"))));
            String body = bodies.removeFirst();   // "HTTP 404" answers that status
            return body.startsWith("HTTP ") ? RestResponse.of(Integer.parseInt(body.substring(5)), Map.of(), "{}")
                : RestResponse.of(200, Map.of(), body);
        }
    }

    private final ConnectorEndpoint endpoint = new ConnectorEndpoint();
    private final QueuedHttp http = new QueuedHttp();

    {
        endpoint.setName("partners");
        endpoint.setMethod("GET");
        endpoint.setPath("/partners");
    }

    private static final Map<String, Object> OFFSET = Map.of("kind", "offset", "offset_param", "offset",
        "limit_param", "limit", "limit", 2, "response_path", "$.items");
    private static final Map<String, Object> PAGE = Map.of("kind", "page", "page_param", "page",
        "total_pages_path", "$.pages", "response_path", "$.items");
    private static final Map<String, Object> CURSOR = Map.of("kind", "cursor", "cursor_param", "cursor",
        "cursor_path", "$.next", "response_path", "$.items");

    private ReadResult<Map<String, Object>> read(String... bodies) {
        return read(1000, OFFSET, bodies);
    }

    /** Every chunk of one run, a fresh reader for each, as the engine builds one. */
    private List<Object> ids(int chunkSize, Map<String, Object> pagination, String... bodies) {
        List<Object> ids = new ArrayList<>();
        ReadResult<Map<String, Object>> read = read(chunkSize, pagination, bodies);
        while (read instanceof ReadResult.HasMore<Map<String, Object>> more) {
            more.records().forEach(row -> ids.add(row.get("id")));
            read = reader().read(chunkSize, more.nextCursor(), ctx);
        }
        return ids;
    }

    private ConnectorContext ctx;
    /** What the endpoint declares beside its pagination. */
    private Map<String, Object> declared = Map.of();
    private static final Map<String, Object> WATERMARK =
        Map.of("incremental", Map.of("mode", "watermark", "param", "since", "watermark_path", "$.u"));

    private static Map<String, Object> with(Map<String, Object> pagination, String key, Object value) {
        Map<String, Object> changed = new HashMap<>(pagination);
        changed.put(key, value);
        return changed;
    }

    private static String page(String rest, int... ids) {
        return "{\"items\":[" + IntStream.of(ids).mapToObj(id -> "{\"id\":" + id + "}").collect(Collectors.joining(",")) + "]" + rest + "}";
    }

    private ReadResult<Map<String, Object>> read(int chunkSize, Map<String, Object> pagination, String... bodies) {
        http.bodies.addAll(List.of(bodies));
        Map<String, Object> config = new HashMap<>(Map.of("base_url", "https://erp.test", "default_rate_limit", "100000/s",
            "pagination", pagination));
        config.putAll(declared);
        ctx = new ConnectorContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1L, "erp", "rest-generic", config,
            new SyncMode.FullRefresh(), null, null, null, null, new OwnedRunScope("test"));
        return reader().read(chunkSize, null, ctx);
    }

    private RestEndpointReader reader() {
        return new RestEndpointReader(endpoint, new RestEndpointReaderChunkingTest.PassThroughAuth(),
            PAGINATIONS, new RateLimiterRegistry(), http, new ObjectMapper(), SecretRefs.of(name -> null));
    }

    /** SOAP's strategy resolves secrets, which production injects into the factory. */
    private static final PaginationFactory PAGINATIONS = new PaginationFactory() {
        @Override
        public PaginationStrategy build(Map<String, Object> cfg) {
            return "soap".equals(cfg.get("kind")) ? new SoapPaginationStrategy(Map.of("page_size", String.valueOf(cfg.get("page_size")),
                "last_page_path", (String) cfg.get("last_page_path"), "response_path", (String) cfg.get("response_path"))) : super.build(cfg);
        }
    };

    private static List<Map<String, Object>> rows(ReadResult<Map<String, Object>> result) {
        return switch (result) {
            case ReadResult.HasMore<Map<String, Object>> more -> more.records();
            case ReadResult.EndOfStream<Map<String, Object>> end -> end.records();
            case ReadResult.EmptyButOpen<Map<String, Object>> open -> List.<Map<String, Object>>of();
        };
    }

    @Test
    void a_first_page_without_the_key_fails_the_run() {
        assertThatThrownBy(() -> read("{\"content\":[{\"id\":1}]}"))
            .isInstanceOf(ConnectorException.class)
            .hasMessage("Endpoint 'partners': pagination.response_path reads nothing on the first page — check it against"
                + " the source's answer (or use the source's preset)");
    }

    @Test
    void a_first_page_with_something_else_than_a_list_fails_the_run() {
        assertThatThrownBy(() -> read("{\"items\":{\"id\":1}}"))
            .isInstanceOf(ConnectorException.class)
            .hasMessage("Endpoint 'partners': pagination.response_path must read a list, not an object");
    }

    @Test
    void a_list_that_is_really_empty_is_a_success_with_zero_rows() {
        assertThat(rows(read("{\"items\":[]}"))).isEmpty();
    }

    @Test
    void a_later_page_without_the_key_ends_the_read_without_failing_it() {
        assertThat(rows(read("{\"items\":[{\"id\":1},{\"id\":2}]}", "{}"))).hasSize(2);
    }

    /** #2834: a source that caps the size asked is read by the rows it answered, chunk by chunk too, up to its total. */
    @ParameterizedTest
    @ValueSource(ints = {1, 1000})
    void a_page_read_of_a_source_that_caps_the_size_reaches_its_total(int chunkSize) {
        Map<String, Object> capped = Map.of("kind", "page", "page_param", "page", "size_param", "size", "size", 4,
            "total_path", "$.total", "response_path", "$.items");
        assertThat(ids(chunkSize, capped, "{\"items\":[{\"id\":1},{\"id\":2}],\"total\":5}",
            "{\"items\":[{\"id\":3},{\"id\":4}],\"total\":5}", "{\"items\":[{\"id\":5}],\"total\":5}")).containsExactly(1, 2, 3, 4, 5);
    }

    /**
     * A source that cuts its page, then leaves a row out of it: 7 rows, 3 hidden, two by two. The rows answered move the next
     * page back on one read already, so their count reaches the total before the last row: only an empty page ends the read.
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 1000})
    void a_row_left_out_of_a_page_hides_no_other(int chunkSize) {
        String total = ",\"total\":6";
        assertThat(ids(chunkSize, with(OFFSET, "total_path", "$.total"), page(total, 1, 2), page(total, 4), page(total, 4, 5),
            page(total, 6, 7), page(total))).containsExactly(1, 2, 4, 4, 5, 6, 7);
        assertThat(http.offsets).containsExactly("0", "2", "3", "5", "7");
    }

    /** XML has no empty list: the element that holds the rows is there, and holds none. Its page was announced, and is one. */
    @Test
    void an_announced_xml_page_with_no_row_ends_the_read() {
        declared = Map.of("response_format", "xml");
        Map<String, Object> xml = Map.of("kind", "page", "page_param", "page", "total_pages_path", "$.pages", "response_path", "$.rows.row");
        String first = "<a><rows count=\"1\"><row><id>1</id></row></rows><pages>2</pages></a>";
        assertThat(ids(1, xml, first, "<a><rows/><pages>2</pages></a>")).containsExactly("1");
        assertThat(ids(1, xml, first, "<a><rows count=\"0\"/><pages>2</pages></a>")).containsExactly("1");
        assertThatThrownBy(() -> ids(1, xml, first, "<a><fault>quota</fault></a>")).hasMessageContaining("announced one more page");
    }

    private static final String ENVELOPE = "<e:Envelope xmlns:e=\"http://schemas.xmlsoap.org/soap/envelope/\"><e:Body>%s</e:Body></e:Envelope>";

    /** What a service answers when nothing changed since the last run, in SOAP. */
    private ReadResult<Map<String, Object>> soapRead(String responsePath, String body) {
        declared = Map.of("kind", "soap", "header", "", "body", "<q/>");
        return read(1000, Map.of("kind", "soap", "page_size", 10, "last_page_path", "$.Body.R.LastPage", "response_path", responsePath),
            ENVELOPE.formatted(body));
    }

    /** #2887: XML has no empty list. A feed with nothing new failed every night that nothing had changed. */
    @ParameterizedTest
    @ValueSource(strings = {"<R><L></L></R>", "<R><L/><LastPage>1</LastPage></R>", "<R><L> \n </L></R>",
        "<R><L xmlns:i=\"http://www.w3.org/2001/XMLSchema-instance\" i:nil=\"true\"/></R>", "<R><L><C i:nil=\"true\" xmlns:i=\"http://www.w3.org/2001/XMLSchema-instance\"/></L></R>"})
    void a_soap_first_page_whose_list_holds_no_row_is_a_success_with_zero_rows(String body) {
        assertThat(rows(soapRead("$.Body.R.L.C", body))).isEmpty();
    }

    /** The feed of the ticket: only what changed is asked, and nothing did. */
    @Test
    void an_incremental_soap_read_with_nothing_new_is_a_success_with_zero_rows() {
        declared = new HashMap<>(WATERMARK);
        declared.putAll(Map.of("kind", "soap", "header", "", "body", "<q/>"));
        assertThat(rows(read(1000, Map.of("kind", "soap", "page_size", 10, "last_page_path", "", "response_path", "$.Body.R.L.C"),
            ENVELOPE.formatted("<R><L></L></R>")))).isEmpty();
    }

    /** The rows stand beside the flag the manifest names: with none, the element holds the flag alone. */
    @Test
    void the_fields_the_manifest_names_are_no_row_under_another_name() {
        assertThat(rows(soapRead("$.Body.R.C", "<R><LastPage>true</LastPage><Error_spcMessage/></R>"))).isEmpty();
    }

    /** Anything else there may be the rows under another name, or an error: the run still fails (#1806). */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "$.Body.R.L.C|<R><L><Customer><id>1</id></Customer></L></R>",
        "$.Body.R.L.C|<R><L><Customer>1</Customer></L></R>",
        "$.Body.R.C|<R><LastPage>true</LastPage><Error>quota</Error></R>",
        "$.Body.R.L.C|<R><Error>quota</Error></R>",
        "$.Body.R.L.C|<R/>",
        "$.Body.R.L.C|<Other><L/></Other>"})
    void a_soap_first_page_that_holds_something_else_fails_the_run(String responsePath, String body) {
        assertThatThrownBy(() -> soapRead(responsePath, body)).isInstanceOf(ConnectorException.class)
            .hasMessageContaining("pagination.response_path reads nothing on the first page");
    }

    private ReadResult<Map<String, Object>> xmlRead(Map<String, Object> pagination, String body) {
        declared = Map.of("response_format", "xml");
        return read(1000, pagination, body);
    }

    @Test
    void a_rest_xml_first_page_whose_list_holds_no_row_is_a_success_with_zero_rows() {
        Map<String, Object> none = Map.of("kind", "none", "response_path", "$.list.c");
        assertThat(rows(xmlRead(none, "<r><list/></r>"))).isEmpty();
        assertThat(rows(xmlRead(none, "<r><list></list><at>2026-01-01</at></r>"))).isEmpty();
        assertThat(rows(xmlRead(Map.of("kind", "none", "response_path", "$.c"), "<r/>"))).as("the root holds the rows").isEmpty();
        assertThat(rows(xmlRead(with(none, "total_path", "$.list['@count']"), "<r><list count=\"0\"/></r>"))).as("the count is named").isEmpty();
    }

    @Test
    void a_rest_xml_first_page_that_holds_something_else_fails_the_run() {
        Map<String, Object> none = Map.of("kind", "none", "response_path", "$.list.c");
        for (String body : List.of("<r><list><d><id>1</id></d></list></r>", "<r><list error=\"quota\"/></r>", "<r><error>quota</error></r>", "<r/>", "")) {
            assertThatThrownBy(() -> xmlRead(none, body)).as(body)
                .hasMessageContaining("pagination.response_path reads nothing on the first page");
        }
    }

    /** SOAP writes an attribute beside the rows with no mark: what every page's element holds is no error. */
    @Test
    void an_announced_soap_page_with_no_row_ends_the_read() {
        declared = Map.of("kind", "soap", "header", "", "body", "<q><off>{{cursor}}</off></q>");
        Map<String, Object> soap = Map.of("kind", "soap", "page_size", 1, "last_page_path", "$.Body.list.lastpage", "response_path", "$.Body.list.row");
        String envelope = "<e:Envelope xmlns:e=\"http://schemas.xmlsoap.org/soap/envelope/\"><e:Body>%s</e:Body></e:Envelope>";
        assertThat(ids(1000, soap, envelope.formatted("<list lastpage=\"false\"><row><id>1</id></row></list>"),
            envelope.formatted("<list lastpage=\"true\"/>"))).containsExactly("1");
    }

    /** The total is the whole list's, the read asks for what changed: it announces nothing of it. */
    @Test
    void a_total_that_ignores_the_filter_announces_no_page() {
        declared = WATERMARK;
        assertThat(ids(1000, with(OFFSET, "total_path", "$.total"), page(",\"total\":1000", 1, 2, 3), "{\"total\":1000}")).containsExactly(1, 2, 3);
        assertThat(ids(1000, PAGE, page(",\"pages\":5000", 1), page(",\"pages\":5000"))).containsExactly(1);
    }

    /** A page count that is too high (it points at a row count) is not followed page by page. */
    @Test
    void a_few_holes_in_a_row_are_the_end() {
        String pages = ",\"pages\":5000";
        assertThat(ids(1, PAGE, page(pages, 1), page(pages), page(pages, 2), page(pages), page(pages), page(pages))).containsExactly(1, 2);
        assertThat(http.bodies).isEmpty();
    }

    /** The list lost a row under the read, and its last page the key with it: the list is read again (#1771), as it was. */
    @Test
    void a_list_that_shrinks_is_read_again_before_any_page_is_judged() {
        assertThat(ids(1000, with(OFFSET, "total_path", "$.total"), page(",\"total\":5", 1, 2), page(",\"total\":5", 3, 4), "{\"total\":4}",
            page(",\"total\":4", 1, 2), page(",\"total\":4", 3, 4))).containsExactly(1, 2, 3, 4, 1, 2, 3, 4);
    }

    /** Some sources refuse an offset past their last row, or that is no multiple of the limit: after a short page, the end. */
    @ParameterizedTest
    @ValueSource(ints = {400, 404, 416})
    void an_offset_refused_after_a_short_page_ends_the_read(int status) {
        assertThat(ids(1, OFFSET, page("", 1, 2), page("", 3), "HTTP " + status)).containsExactly(1, 2, 3);
        assertThatThrownBy(() -> ids(1, OFFSET, page("", 1, 2), "HTTP " + status)).as("after a full page")
            .hasMessageContaining("HTTP " + status);
        assertThatThrownBy(() -> ids(1, with(OFFSET, "total_path", "$.total"), page(",\"total\":9", 1), "HTTP " + status))
            .as("with rows announced").hasMessageContaining("HTTP " + status);
    }

    /** Past its window a source refuses the offset as past its end: only a page shorter than the others looks like a tail. */
    @Test
    void an_offset_refused_after_pages_all_as_short_fails_the_read() {
        Map<String, Object> capped = with(OFFSET, "limit", 100);
        assertThatThrownBy(() -> ids(1, capped, page("", 1, 2), page("", 3, 4), "HTTP 400")).hasMessageContaining("HTTP 400");
        assertThat(ids(1, capped, page("", 5, 6), page("", 7), "HTTP 400")).containsExactly(5, 6, 7);
    }

    /**
     * The offset rounded down to a page: the tail comes again, and so it does one page further, or nothing. The first page
     * again, or one as large as the others, is a source the offset does not reach: 50 rows of 1,000, had it capped the size.
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 1000})
    void the_page_after_a_short_one_that_is_that_one_again_is_the_end(int chunkSize) {
        for (String further : new String[] {page("", 3), page(""), "HTTP 416"}) {
            assertThat(ids(chunkSize, OFFSET, page("", 1, 2), page("", 3), page("", 3), further, further)).containsExactly(1, 2, 3);
            http.bodies.clear();
        }
        assertThatThrownBy(() -> ids(chunkSize, OFFSET, page("", 1), page("", 1))).hasMessageContaining("the same page twice in a row");
        Map<String, Object> capped = with(OFFSET, "limit", 100);
        assertThatThrownBy(() -> ids(chunkSize, capped, page("", 1, 2), page("", 3, 4), page("", 3, 4)))
            .hasMessageContaining("the same page twice in a row");
        assertThatThrownBy(() -> ids(chunkSize, with(OFFSET, "total_path", "$.total"), page(",\"total\":9", 1), page(",\"total\":9", 1)))
            .as("with rows announced").hasMessageContaining("the same page twice in a row");
    }

    /** Rows left out of the page after the tail, as many as were new: the tail comes again there too, and more rows follow. */
    @ParameterizedTest
    @ValueSource(ints = {1, 1000})
    void rows_hidden_after_a_short_page_do_not_end_the_read(int chunkSize) {
        assertThat(ids(chunkSize, OFFSET, page("", 1, 2), page("", 3), page("", 3), page("", 4, 5), page("", 6), page("", 6),
            page("", 7), page(""))).containsExactly(1, 2, 3, 4, 5, 6, 7);
        assertThat(http.offsets).containsExactly("0", "2", "3", "4", "6", "7", "8", "9");
        String total = ",\"total\":4";
        assertThat(ids(chunkSize, with(OFFSET, "total_path", "$.total"), page(total, 1, 2), page(total, 3), page(total, 3), page(total, 4),
            page(total))).as("with rows announced").containsExactly(1, 2, 3, 4);
    }

    /** The source caps the size: further is after the rows it answered, never the limit asked, which would jump over 4 and 5. */
    @ParameterizedTest
    @ValueSource(ints = {1, 1000})
    void after_the_tail_again_the_next_offset_jumps_over_no_row_of_a_capped_source(int chunkSize) {
        assertThat(ids(chunkSize, with(OFFSET, "limit", 100), page("", 1, 2), page("", 3), page("", 3), page("", 4, 5), page("")))
            .containsExactly(1, 2, 3, 4, 5);
        assertThat(http.offsets).containsExactly("0", "2", "3", "4", "6");
    }

    /**
     * The page that came again says how many rows there are now, and the list grew: it is read once more, like one that grows on
     * any page. Whether the total moves on the page's first return or on a later one.
     */
    @ParameterizedTest
    @CsvSource({"1, 0", "1000, 0", "1, 1", "1000, 1"})
    void a_total_that_grows_on_the_page_that_came_again_reads_the_list_once_more(int chunkSize, int returnsBefore) {
        String was = ",\"total\":" + (3 + returnsBefore);
        String now = ",\"total\":5";
        List<String> pages = new ArrayList<>(List.of(page(was, 1, 2), page(was, 3)));
        for (int i = 0; i < returnsBefore; i++) pages.add(page(was, 3));
        pages.addAll(List.of(page(now, 3), page(now, 1, 2), page(now, 3), page(now, 4, 5), page(now)));

        List<Object> read = ids(chunkSize, with(with(OFFSET, "limit", 100), "total_path", "$.total"), pages.toArray(String[]::new));

        assertThat(read).containsExactly(1, 2, 3, 3, 1, 2, 3, 4, 5);
        assertThat(http.offsets).endsWith("0", "2", "3", "5");
    }

    /**
     * A source of nine rows that cuts three by three, whatever is asked, then hides some: every way to hide them. An empty page
     * says that nothing is left, so three hidden in a row with rows behind are left out. The read gives every other row, or fails.
     */
    @ParameterizedTest
    @ValueSource(ints = {3, 100})
    void a_read_that_ends_has_every_row_whichever_the_source_hides(int limit) {
        int completed = 0;
        for (int hidden = 0; hidden < 1 << 9; hidden++) {
            int mask = hidden;
            List<Object> visible = IntStream.range(0, 9).filter(at -> (mask >> at & 1) == 0).<Object>mapToObj(at -> at + 1).toList();
            if (visible.isEmpty() || IntStream.range(0, 6).anyMatch(at -> (mask >> at & 7) == 7 && mask >> at + 3 != (1 << 6 - at) - 1)) continue;
            http.source = offset -> page("", IntStream.range(offset, Math.min(9, offset + 3)).filter(at -> (mask >> at & 1) == 0)
                .map(at -> at + 1).toArray());
            try {
                assertThat(new LinkedHashSet<>(ids(1, with(OFFSET, "limit", limit)))).as("hidden: %s", Integer.toBinaryString(mask))
                    .containsExactlyElementsOf(visible);
                completed++;
            } catch (ConnectorException refused) {
                assertThat(refused).hasMessageContaining("the same page twice in a row");
            }
        }
        assertThat(completed).as("reads that end").isGreaterThan(250);
    }

    /** The offset rounded down to a page of four, of which two rows come: 3 and 4 are at no offset, and the read says so. */
    @Test
    void a_source_that_rounds_the_offset_and_caps_the_size_is_refused() {
        http.source = offset -> page("", IntStream.range(offset / 4 * 4, Math.min(9, offset / 4 * 4 + 2)).map(at -> at + 1).toArray());
        assertThatThrownBy(() -> ids(1, with(OFFSET, "limit", 4))).hasMessageContaining("the same page twice in a row");
    }

    /** The size capped to a divisor of the total: no page is shorter than the others, and the total says that all is read. */
    @ParameterizedTest
    @ValueSource(ints = {1, 1000})
    void once_the_total_is_read_a_refused_offset_or_the_last_page_again_is_the_end(int chunkSize) {
        Map<String, Object> capped = with(with(OFFSET, "limit", 100), "total_path", "$.total");
        String total = ",\"total\":4";
        for (String past : new String[] {"HTTP 404", page(total, 3, 4)}) {
            assertThat(ids(chunkSize, capped, page(total, 1, 2), page(total, 3, 4), past, past)).containsExactly(1, 2, 3, 4);
            http.bodies.clear();
        }
        String grown = ",\"total\":6";
        assertThat(ids(chunkSize, capped, page(total, 1, 2), page(total, 3, 4), page(grown, 3, 4), page(grown, 1, 2), page(grown, 3, 4),
            page(grown, 5, 6), page(grown))).as("the total grew on the last page again").containsExactly(1, 2, 3, 4, 3, 4, 1, 2, 3, 4, 5, 6);
        assertThatThrownBy(() -> ids(chunkSize, capped, page(",\"total\":6", 1, 2), page(",\"total\":6", 3, 4), "HTTP 404"))
            .hasMessageContaining("HTTP 404");
    }

    /** A row that comes twice may carry another date each time, and two rows without a key may be alike: its key tells it. */
    @ParameterizedTest
    @ValueSource(ints = {1, 1000})
    void a_row_that_came_twice_is_known_by_its_key(int chunkSize) {
        declared = Map.of("target", Map.of("table", "ext.t", "unique_key", "$.id"));
        String page = "{\"items\":[%s],\"total\":3}";
        assertThat(ids(chunkSize, with(with(OFFSET, "total_path", "$.total"), "limit", 3), page.formatted("{\"id\":1},{\"id\":2,\"at\":1}"),
            page.formatted("{\"id\":2,\"at\":2},{\"id\":3}"), page.formatted(""))).containsExactly(1, 2, 2, 3);
    }

    /**
     * Rows a, b, c, d with four hidden among them, three by three: b comes twice, and the read ends on a page all hidden. Four
     * rows were answered and four declared, and d is not among them.
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 1000})
    void a_row_that_came_twice_stands_for_no_other(int chunkSize) {
        String total = ",\"total\":4";
        assertThatThrownBy(() -> ids(chunkSize, with(with(OFFSET, "total_path", "$.total"), "limit", 3), page(total, 1, 2), page(total, 2, 3),
            page(total))).hasMessageContaining("declared 4 rows but this run returned 3");
    }

    /** A total that moves under a filtering read starts nothing again: its page is one more, here the tail. */
    @Test
    void a_total_that_moves_under_a_filtering_read_leaves_its_page_counted() {
        declared = WATERMARK;
        assertThat(ids(1000, with(OFFSET, "total_path", "$.total"), page(",\"total\":4", 1, 2), page(",\"total\":5", 3), "HTTP 400"))
            .containsExactly(1, 2, 3);
    }

    /** Some languages write an empty list as an empty object, or as nothing at all. */
    @ParameterizedTest
    @ValueSource(strings = {"{}", "\"\"", "false", "null"})
    void a_later_page_that_writes_its_empty_list_otherwise_ends_the_read(String empty) {
        assertThat(ids(1, OFFSET, page("", 1, 2), page("", 3), "{\"items\":" + empty + "}")).containsExactly(1, 2, 3);
        assertThatThrownBy(() -> ids(1, OFFSET, page("", 1, 2), page("", 3), "{\"items\":" + empty + ",\"error\":\"quota\"}"))
            .hasMessageContaining("a field no page had: error");
        assertThatThrownBy(() -> ids(1, with(OFFSET, "total_path", "$.total"), page(",\"total\":9", 1, 2), "{\"items\":" + empty + ",\"total\":9}"))
            .hasMessageContaining("the source announced one more page");
    }

    /** What is under a field may be data, a customer's address: the refusal names the field alone. */
    @Test
    void a_refusal_names_no_key_that_may_be_data() {
        assertThatThrownBy(() -> ids(1, CURSOR, "{\"items\":[{\"id\":1}],\"next\":\"a\",\"errors\":{}}",
                "{\"errors\":{\"lea@example.com\":\"quota\"}}"))
            .hasMessageContaining("a field no page had, under errors").hasMessageNotContaining("lea");
    }

    /** Keys that are data, others on each page, name no envelope: past a number of them, a new one tells nothing. */
    @Test
    void fields_that_are_data_do_not_pile_up_and_judge_no_last_page() {
        String[] pages = new String[7];
        for (int p = 0; p < 6; p++) {
            int from = p * 45;
            pages[p] = "{\"items\":[{\"id\":" + p + "}],\"next\":\"c" + p + "\",\"counts\":{" + IntStream.range(from, from + 45)
                .mapToObj(i -> "\"brand" + i + "\":1").collect(Collectors.joining(",")) + "}}";
        }
        pages[6] = "{\"counts\":{\"brand900\":1}}";
        assertThat(ids(1, CURSOR, pages)).hasSize(6);
    }

    // ── #2834: a later page that is not one ─────────────────────────────────────────────────────

    /** Chunk by chunk too: what the pages before showed lives in the cursor. */
    @ParameterizedTest
    @ValueSource(ints = {1, 1000})
    void an_error_body_in_200_after_page_one_fails_the_read(int chunkSize) {
        assertThatThrownBy(() -> ids(chunkSize, CURSOR, "{\"items\":[{\"id\":1}],\"next\":\"a\"}",
                "{\"items\":[{\"id\":2}],\"next\":\"b\"}", "{\"error\":\"timeout for lea@example.com\"}"))
            .isInstanceOf(ConnectorException.class)
            .hasMessage("Endpoint 'partners': a page after the first holds no list where pagination.response_path reads, and a"
                + " field no page had: error — it looks like an error answered in HTTP 200; refusing to report a partial"
                + " extract as a complete one (if it is the source's last page, declare what says so: has_more_path or"
                + " total_path)");
    }

    /** The envelope every page carries, its error at last filled in; a SOAP answer, one level down. */
    @ParameterizedTest
    @ValueSource(strings = {
        "{\"ok\":false,\"items\":null,\"error\":{\"code\":429},\"meta\":{\"took\":3}}",
        "{\"ok\":true,\"meta\":{\"took\":3,\"failure\":\"quota\"}}"})
    void a_field_no_page_had_filled_in_is_told_from_a_last_page(String body) {
        assertThatThrownBy(() -> ids(1000, CURSOR,
                "{\"ok\":true,\"items\":[{\"id\":1}],\"error\":null,\"next\":\"a\",\"meta\":{\"took\":2}}", body))
            .hasMessageContaining("a field no page had");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"items\":null,\"pages\":5}", "{\"pages\":5}", "{\"error\":\"quota exceeded\"}", "{}"})
    void a_page_the_source_had_announced_and_answers_without_a_list_fails_the_read(String third) {
        assertThatThrownBy(() -> ids(1000, PAGE, "{\"items\":[{\"id\":1}],\"pages\":5}", "{\"items\":[{\"id\":2}],\"pages\":5}", third))
            .hasMessageContaining("the source announced one more page, and answered it with no list");
    }

    /** A page emptied after it was cut (a row filtered out): the source counts five, all are asked for. */
    @Test
    void an_empty_page_before_the_last_one_counted_is_a_hole_not_the_end() {
        assertThat(ids(1000, PAGE, "{\"items\":[{\"id\":1}],\"pages\":3}", "{\"items\":[],\"pages\":3}",
            "{\"items\":[{\"id\":3}],\"pages\":3}")).containsExactly(1, 3);
    }

    /** What a source may answer past its last row: the key dropped, a null list, the page before this one named. */
    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"items\":null}", "{\"next\":null}", "{\"items\":null,\"next\":null,\"previous_page\":\"/p1\"}",
        "{\"items\":[]}"})
    void a_last_page_that_drops_its_list_still_ends_the_read(String last) {
        assertThat(ids(1000, CURSOR, "{\"items\":[{\"id\":1}],\"next\":\"a\"}", last)).containsExactly(1);
    }

    @Test
    void a_later_page_with_something_else_than_a_list_fails_the_read() {
        assertThatThrownBy(() -> ids(1000, CURSOR, "{\"items\":[{\"id\":1}],\"next\":\"a\"}", "{\"items\":\"none\"}"))
            .hasMessage("Endpoint 'partners': pagination.response_path must read a list, not a string");
    }

    /** The source serves one row whatever the limit, or leaves a row out of a page: only an empty page ends the read. */
    @Test
    void an_offset_read_goes_on_after_a_short_page() {
        assertThat(ids(1000, OFFSET, "{\"items\":[{\"id\":1}]}", "{\"items\":[{\"id\":2},{\"id\":3}]}", "{\"items\":[{\"id\":4}]}",
            "{\"items\":[]}")).containsExactly(1, 2, 3, 4);
        assertThat(http.offsets).containsExactly("0", "1", "3", "4");
    }

    /** A declared total spares the last request, when every page before it was full. */
    @Test
    void an_offset_read_stops_at_the_declared_total() {
        Map<String, Object> counted = new HashMap<>(OFFSET);
        counted.put("total_path", "$.total");
        assertThat(ids(1000, counted, page(",\"total\":3", 1, 2), page(",\"total\":3", 3))).containsExactly(1, 2, 3);
    }
}

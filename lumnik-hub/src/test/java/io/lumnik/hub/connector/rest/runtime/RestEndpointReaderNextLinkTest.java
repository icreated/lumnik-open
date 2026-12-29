package io.lumnik.hub.connector.rest.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.api.types.SyncMode;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.RestHttpClient;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.RestResponse;
import io.lumnik.hub.connector.rest.auth.ApiKeyAuthProviderFactory;
import io.lumnik.hub.connector.rest.auth.AuthProvider;
import io.lumnik.hub.connector.rest.auth.AuthProviderRegistry;
import io.lumnik.hub.connector.rest.auth.AuthSpec;
import io.lumnik.hub.connector.rest.pagination.PaginationFactory;
import io.lumnik.hub.connector.rest.reliability.RateLimiterRegistry;
import io.lumnik.hub.connector.runtime.OwnedRunScope;
import io.lumnik.hub.connector.secret.SecretRefs;
import io.lumnik.hub.testsupport.TestOutbound;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** #2810: a source that repeats the URL key in the link to its next page is read to its end, and the key is kept nowhere. */
class RestEndpointReaderNextLinkTest {

    private static final String KEY = "KEY/12345";
    private static final Map<String, Object> BODY_LINK = Map.of("kind", "body-link", "link_path", "$.next", "response_path", "$.items");
    private static final Map<String, Object> LINK_HEADER = Map.of("kind", "link-header", "response_path", "$.items");

    /** Three pages of one row, each naming its own address and the next one's, the key in both. */
    private static final class Source extends RestHttpClient {
        final List<RestRequest> asked = new ArrayList<>();
        final String query;
        final boolean inHeader;

        /** @param query what follows the address's {@code ?}, {@code N} for its page's number */
        Source(String query, boolean inHeader) {
            super(TestOutbound.ADDRESSES);
            this.query = query;
            this.inHeader = inHeader;
        }

        @Override public RestResponse execute(RestRequest req) {
            asked.add(req);
            int page = req.url().contains("page=3") ? 3 : req.url().contains("page=2") ? 2 : 1;
            String next = page == 3 ? null : link(page + 1);
            String body = "{\"items\":[{\"id\":" + page + ",\"self\":\"" + link(page) + "\"}]"
                + (next == null || inHeader ? "" : ",\"next\":\"" + next + "\"") + "}";
            return RestResponse.of(200, next == null || !inHeader ? Map.of()
                : Map.of("Link", List.of("<" + next + ">; rel=\"next\"")), body);
        }

        private String link(int page) {
            return "https://erp.test/x?" + query.replace("N", "" + page) + "#top";
        }
    }

    /** #2814: the parameter that carries the key is the one the auth block names, whatever it is called and in any case. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        "plain              | apikey | apikey=KEY/12345&page=N",
        "URL-encoded        | apikey | apikey=KEY%2F12345&page=N",
        "slash escaped      | apikey | apikey=KEY\\/12345&page=N",
        "all escaped        | apikey | apikey\\u003dKEY\\u002F12345\\u0026page=N",
        "another name       | appid  | appid=KEY/12345&page=N",
        "another case       | apikey | page=N&ApiKey=KEY%2F12345",
        "both               | sig    | page=N\\u0026SIG=KEY\\/12345"})
    void every_page_is_read_and_the_key_is_kept_nowhere(String as, String name, String query) {
        for (boolean inHeader : List.of(false, true)) {
            if (inHeader && query.contains("\\")) continue;   // a header is not JSON: nothing is escaped in it
            Source source = new Source(query, inHeader);
            List<Object> ids = new ArrayList<>();
            List<String> kept = read(source, name, ids);
            assertThat(ids).containsExactly(1, 2, 3);
            assertThat(kept).as("rows and cursors").hasSize(3).noneMatch(text -> text.contains("12345"));
            assertThat(source.asked).as("the key sent once").hasSize(3)
                .allMatch(req -> KEY.equals(req.queryParams().get(name)) && !req.url().toLowerCase().contains(name) && !req.url().contains("#"));
        }
    }

    /** Only the source knows whether its {@code ;} parts two parameters: the link is refused, and kept in no cursor. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "page=N;apikey=KEY/12345",
        "page=N;ApiKey=KEY%2F12345",
        "apikey=KEY/12345;page=N",
        "filter=type:a;apikey=KEY/12345&page=N"})
    void a_link_that_repeats_the_key_beside_a_semicolon_is_refused(String query) {
        for (boolean inHeader : List.of(false, true)) {
            Source source = new Source(query, inHeader);
            assertThatThrownBy(() -> read(source, "apikey", new ArrayList<>())).isInstanceOf(ConnectorException.class)
                .hasMessageContaining("beside a ';'").hasMessageNotContaining("12345");
            assertThat(source.asked).hasSize(1);
        }
    }

    /**
     * A value that holds a {@code ;} is the source's own, and so is a parameter that only looks like a credential: the row
     * keeps it, and the next request sends it, as the source wrote it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"filter=type:a;b=2&page=N", "filter=type:a;apikey=other&page=N", "sortApikey=KEY/123456&page=N", "sort_apikey=KEY/12345&page=N", "filter=type:a;sort_apikey=KEY/12345&page=N",
        "since_token=abc&page=N"})
    void every_other_parameter_is_kept_and_sent_back_as_the_source_wrote_it(String query) {
        for (boolean inHeader : List.of(false, true)) {
            Source source = new Source(query, inHeader);
            List<Object> ids = new ArrayList<>();
            List<String> kept = read(source, "apikey", ids);
            assertThat(ids).containsExactly(1, 2, 3);
            assertThat(kept.get(0)).as("the row").contains("self=https://erp.test/x?" + query.replace("N", "1") + "#top");
            assertThat(source.asked.get(1).url()).isEqualTo("https://erp.test/x?" + query.replace("N", "2"));
        }
    }

    /** Reads the endpoint to its end, one page a chunk: what each chunk keeps, its rows and its cursor. */
    private static List<String> read(Source source, String name, List<Object> ids) {
        ConnectorContext ctx = ctx(source.inHeader ? LINK_HEADER : BODY_LINK, name);
        List<String> kept = new ArrayList<>();
        ConnectorCursor cursor = null;
        while (reader(source).read(1, cursor, ctx) instanceof ReadResult.HasMore<Map<String, Object>> more) {
            more.records().forEach(row -> ids.add(row.get("id")));
            kept.add(more.records() + " " + more.nextCursor().value());
            cursor = more.nextCursor();
        }
        return kept;
    }

    private static RestEndpointReader reader(RestHttpClient http) {
        AuthProviderRegistry keyed = new AuthProviderRegistry() {
            @Override public AuthProvider build(AuthSpec spec) {
                return new ApiKeyAuthProviderFactory(SecretRefs.of(name -> KEY)).build(spec);
            }
        };
        return new RestEndpointReader(new ConnectorEndpoint(), keyed, new PaginationFactory(), new RateLimiterRegistry(), http,
            new ObjectMapper(), SecretRefs.of(name -> null));
    }

    private static ConnectorContext ctx(Map<String, Object> pagination, String name) {
        return new ConnectorContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1L, "erp", "rest-generic",
            Map.of("base_url", "https://erp.test", "default_rate_limit", "100000/s", "pagination", pagination,
                "auth", Map.of("kind", "api-key", "in", "query", "name", name, "value_env", "K")),
            new SyncMode.FullRefresh(), null, null, null, null, new OwnedRunScope("test"));
    }
}

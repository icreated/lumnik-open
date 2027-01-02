package io.lumnik.hub.connector.rest.soap;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.RestResponse;
import io.lumnik.hub.connector.rest.pagination.EndpointConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class SoapPaginationStrategyTest {

    private static final ObjectMapper M = new ObjectMapper();

    private SoapPaginationStrategy strat() {
        return new SoapPaginationStrategy(Map.of(
            "kind", "soap",
            "page_size", "2",
            "last_page_path", "$.Body.Out.LastPage",
            "response_path", "$.Body.Out.ListOfCustomer.Customer"));
    }

    private EndpointConfig cfg() {
        return new EndpointConfig("http://h", "POST", "/svc", Map.of(
            "body", "<In><PageSize>{{page_size}}</PageSize><StartRowNum>{{cursor}}</StartRowNum></In>",
            "soap_action", "A"));
    }

    /** Build a converted (namespace-stripped) response tree the way XmlBodyParser would. */
    private RestResponse converted(boolean lastPage) throws Exception {
        String json = "{\"Body\":{\"Out\":{\"LastPage\":" + lastPage + ",\"ListOfCustomer\":{\"Customer\":[]}}}}";
        return new RestResponse(200, Map.of(), "", M.readTree(json));
    }

    @Test
    void first_seeds_cursor_at_zero() {
        RestRequest r = strat().first(cfg(), null);
        assertThat(r.method()).isEqualTo("POST");
        assertThat(r.body()).contains("<StartRowNum>0</StartRowNum>");
        assertThat(r.body()).contains("<PageSize>2</PageSize>");
    }

    @Test
    void next_advances_the_offset_by_page_size_while_not_last_page() throws Exception {
        SoapPaginationStrategy s = strat();
        s.first(cfg(), null);                       // seed offset = 0
        RestRequest next = s.next(converted(false), null);
        assertThat(next).isNotNull();
        assertThat(next.body()).contains("<StartRowNum>2</StartRowNum>");
    }

    @Test
    void next_advances_the_page_number_while_not_last_page() throws Exception {
        SoapPaginationStrategy s = strat();
        RestRequest first = s.first(cfgWithBody("<In><page>{{page}}</page></In>"), null);
        assertThat(first.body()).contains("<page>1</page>");
        assertThat(s.next(converted(false), null).body()).contains("<page>2</page>");
    }

    private EndpointConfig cfgWithBody(String body) {
        return new EndpointConfig("http://h", "POST", "/svc", Map.of("body", body, "soap_action", "A"));
    }

    @Test
    void next_stops_on_the_last_page() throws Exception {
        SoapPaginationStrategy s = strat();
        s.first(cfg(), null);
        assertThat(s.next(converted(true), null)).isNull();
    }

    @Test
    void next_handles_string_typed_booleans_from_xml() throws Exception {
        // XmlMapper yields text nodes — <LastPage>false</LastPage> becomes the STRING "false".
        // A naive Boolean.equals check would (wrongly) stop after page 1; we must treat it as falsey.
        SoapPaginationStrategy s = strat();
        s.first(cfg(), null);
        String json = "{\"Body\":{\"Out\":{\"LastPage\":\"false\",\"ListOfCustomer\":{\"Customer\":[]}}}}";
        RestResponse stringBool = new RestResponse(200, Map.of(), "", M.readTree(json));
        assertThat(s.next(stringBool, null)).isNotNull();      // "false" => not last page => more
        String last = "{\"Body\":{\"Out\":{\"LastPage\":\"true\",\"ListOfCustomer\":{\"Customer\":[]}}}}";
        SoapPaginationStrategy s2 = strat();
        s2.first(cfg(), null);
        assertThat(s2.next(new RestResponse(200, Map.of(), "", M.readTree(last)), null)).isNull();
    }

    private static RestResponse flagged(String name, String value) throws Exception {
        return new RestResponse(200, Map.of(), "", M.readTree("{\"Body\":{\"Out\":{\"" + name + "\":" + value + "}}}"));
    }

    private SoapPaginationStrategy moreRecords() {
        return new SoapPaginationStrategy(Map.of("kind", "soap", "page_size", "2", "has_more_path", "$.Body.Out.More",
            "response_path", "$.Body.Out.Customer"));
    }

    /** #2887: XML Schema writes a boolean as 1 or 0 too. 0 was read as the last page: a third of the rows, Completed. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"\"0\"|true", "\"1\"|false", "0|true", "1|false", "\" 0 \"|true", "\"FALSE\"|true", "\"True\"|false",
        "\"\"|false", "null|false"})
    void a_flag_is_read_in_every_spelling_of_xml_schema(String value, boolean anotherPage) throws Exception {
        SoapPaginationStrategy last = strat();
        last.first(cfg(), null);
        assertThat(last.next(flagged("LastPage", value), null) != null).as("last_page_path").isEqualTo(anotherPage);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"\"1\"|true", "\"0\"|false", "\"true\"|true", "\"false\"|false", "\"\"|false"})
    void has_more_path_reads_the_same_spellings(String value, boolean anotherPage) throws Exception {
        SoapPaginationStrategy more = moreRecords();
        more.first(cfg(), null);
        assertThat(more.next(flagged("More", value), null) != null).isEqualTo(anotherPage);
    }

    /** Any other value says nothing of the pages that follow: the run fails, and names the key, never the value. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"\"N\"|a string", "\"Y\"|a string", "\"2\"|a string", "7|a number", "{\"a\":\"N\"}|an object"})
    void a_flag_that_is_no_boolean_is_refused(String value, String type) throws Exception {
        SoapPaginationStrategy last = strat();
        last.first(cfg(), null);
        assertThatThrownBy(() -> last.next(flagged("LastPage", value), null)).isInstanceOf(ConnectorException.class)
            .hasMessage("pagination.last_page_path must read true, false, 1 or 0: it reads " + type + " that is none of them");
        SoapPaginationStrategy more = moreRecords();
        more.first(cfg(), null);
        assertThatThrownBy(() -> more.next(flagged("More", value), null)).hasMessageStartingWith("pagination.has_more_path must read true");
    }

    @Test
    void non_numeric_page_size_fails_fast() {
        assertThatThrownBy(() -> new SoapPaginationStrategy(Map.of(
                "kind", "soap", "page_size", "abc", "response_path", "$.Body.Out.Items")))
            .isInstanceOf(ConfigValidationException.class);
    }

    @Test
    void zero_page_size_fails_fast() {
        assertThatThrownBy(() -> new SoapPaginationStrategy(Map.of(
                "kind", "soap", "page_size", "0", "response_path", "$.Body.Out.Items")))
            .isInstanceOf(ConfigValidationException.class);
    }

    @Test
    void blank_last_page_path_is_treated_as_absent() throws Exception {
        // An empty string from YAML must not reach JsonPathExtractor.read("") — that throws.
        SoapPaginationStrategy s = new SoapPaginationStrategy(Map.of(
            "kind", "soap", "page_size", "2", "response_path", "$.Body.Out.Items",
            "last_page_path", ""));   // blank = absent → fall back to short-page stop
        s.first(cfg(), null);
        String json = "{\"Body\":{\"Out\":{\"Items\":[]}}}";
        RestResponse empty = new RestResponse(200, Map.of(), "", M.readTree(json));
        assertThat(s.next(empty, null)).isNull();  // 0 items < pageSize=2 → short-page stop
    }

    @Test
    void next_carries_connector_headers_from_current() throws Exception {
        SoapPaginationStrategy s = strat();
        s.first(cfg(), null);
        RestRequest current = new RestRequest("POST", "http://h/svc",
            Map.of("X-Api-Version", "2", "X-Tenant", "acme"), Map.of(), "");
        RestRequest next = s.next(converted(false), current);
        assertThat(next).isNotNull();
        // connector-level headers are carried forward to subsequent pages
        assertThat(next.headers()).containsEntry("X-Api-Version", "2");
        assertThat(next.headers()).containsEntry("X-Tenant", "acme");
        // SOAP-specific headers (Content-Type, SOAPAction) still present and override base
        assertThat(next.headers()).containsKey("Content-Type");
        assertThat(next.headers()).containsKey("SOAPAction");
    }

    /** #2814: what the manifest declares as a credential stays one; and the same request is still seen as the same (#1387). */
    @Test
    void next_carries_what_the_manifest_declares_as_a_credential() throws Exception {
        SoapPaginationStrategy s = strat();
        s.first(cfg(), null);
        RestRequest current = new RestRequest("POST", "http://h/svc", Map.of(), Map.of(), "")
            .withCredentialHeader("X-Signature", "sig").withCredentialQuery("appid", "key");
        RestRequest next = s.next(converted(false), current);
        assertThat(next.credentialHeaders()).containsExactly("X-Signature");
        assertThat(next.credentialParams()).containsExactly("appid");
    }

    @Test
    void next_carries_query_params_from_current() throws Exception {
        SoapPaginationStrategy s = strat();
        s.first(cfg(), null);
        RestRequest current = new RestRequest("POST", "http://h/svc",
            Map.of(), Map.of("watermark", "2026-01-01"), "");
        RestRequest next = s.next(converted(false), current);
        assertThat(next).isNotNull();
        assertThat(next.queryParams()).containsEntry("watermark", "2026-01-01");
    }

    @Test
    void env_placeholder_resolves_through_the_registry_not_the_hubs_environment() throws Exception {
        // #2000: {{env:NAME}} keeps its syntax, but NAME is a tenant secret. A JVM property of the same name
        // is not read, nor any OS variable.
        String key = "LUMNIK_SOAP_TEST_2000";
        System.setProperty(key, "from-a-jvm-property");
        try {
            EndpointConfig ec = new EndpointConfig("http://h", "POST", "/svc", Map.of(
                "body", "<In><Token>{{env:" + key + "}}</Token><Path>{{env:PATH}}</Path></In>",
                "soap_action", "A"));
            Map<String, String> soap = Map.of("kind", "soap", "page_size", "10", "response_path", "$.Body.Out.Items");

            RestRequest r = new SoapPaginationStrategy(soap, n -> Map.of(key, "tok123", "PATH", "p").get(n)).first(ec, null);
            assertThat(r.body()).contains("<Token>tok123</Token>").contains("<Path>p</Path>");

            assertThatThrownBy(() -> new SoapPaginationStrategy(soap, n -> null).first(ec, null))
                .hasMessageContaining("unresolved secret/env placeholder: " + key);
        } finally {
            System.clearProperty(key);
        }
    }

    @Test
    void items_reads_the_response_path() throws Exception {
        String json = "{\"Body\":{\"Out\":{\"ListOfCustomer\":{\"Customer\":"
            + "[{\"Id\":\"a\"},{\"Id\":\"b\"}]}}}}";
        RestResponse resp = new RestResponse(200, Map.of(), "", M.readTree(json));
        assertThat(strat().items(resp)).hasSize(2);
    }
}

package io.lumnik.hub.connector.rest.auth;

import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.RestResponse;
import io.lumnik.hub.connector.rest.soap.XmlBodyParser;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;

class SecretRedactorTest {
    @Test void redacts_bearer() { assertEquals("Bearer <redacted>", SecretRedactor.redactHeader("Authorization", "Bearer sk_live_xyz")); }
    @Test void redacts_api_key() { assertEquals("<redacted>", SecretRedactor.redactHeader("X-API-Key", "secret")); }
    @Test void passthrough()    { assertEquals("application/json", SecretRedactor.redactHeader("Content-Type", "application/json")); }

    // ── a source that echoes the credential it received (#1393 security review, #1394 reviews) ──

    /** An error body: not ingested, so the bare value goes too. */
    private static String echoed(RestRequest signed, String body) {
        return SecretRedactor.withoutEchoedCredentials(RestResponse.of(401, Map.of(), body), signed, () -> false).body();
    }

    @Test void an_echoed_bearer_is_replaced_as_sent_json_escaped_and_url_encoded() {
        RestRequest signed = RestRequest.get("https://saas.example/orders").withHeader("Authorization", "Bearer ab/cd+ef==gh");
        assertThat(echoed(signed, "{\"seen\":\"Bearer ab/cd+ef==gh\"}")).isEqualTo("{\"seen\":\"Bearer <redacted>\"}");
        assertThat(echoed(signed, "{\"seen\":\"Bearer ab\\/cd+ef==gh\"}")).isEqualTo("{\"seen\":\"Bearer <redacted>\"}");
        assertThat(echoed(signed, "token=ab%2Fcd%2Bef%3D%3Dgh")).isEqualTo("token=<redacted>");
    }

    @Test void a_basic_pair_is_replaced_encoded_and_decoded() {
        String pair = "lumnik:the-password";
        String b64 = Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
        RestRequest signed = RestRequest.get("https://erp.example/x").withHeader("Authorization", "Basic " + b64);
        assertThat(echoed(signed, "got " + b64 + " for " + pair)).isEqualTo("got <redacted> for <redacted>")
            .doesNotContain("the-password");
    }

    @Test void an_api_key_in_a_header_or_the_query_is_replaced() {
        RestRequest signed = RestRequest.get("https://erp.example/x").withHeader("X-API-Key", "header-key-value")
            .withQuery("apikey", "query-key-value").withQuery("page", "1234567890");
        assertThat(echoed(signed, "header-key-value query-key-value page 1234567890"))
            .isEqualTo("<redacted> <redacted> page 1234567890");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "12345678"})
    void a_body_to_ingest_loses_the_structured_forms_only_whatever_the_credential_s_length(String token) {
        // Reviews of #1394: no length tells a bare credential from data — {"customer_id":12345678} stays as written.
        RestRequest signed = RestRequest.get("https://erp.example/x").withHeader("Authorization", "Bearer " + token)
            .withQuery("apikey", token);
        RestResponse data = RestResponse.of(200, Map.of(), "{\"customer_id\":" + token + ",\"code\":\"" + token + "\"}");
        assertThat(SecretRedactor.withoutEchoedCredentials(data, signed, () -> true).json()).isSameAs(data.json());
        RestResponse echo = RestResponse.of(200, Map.of(),
            "{\"seen\":\"Bearer " + token + "\",\"url\":\"/x?apikey=" + token + "\",\"id\":" + token + "}");
        assertThat(SecretRedactor.withoutEchoedCredentials(echo, signed, () -> true).body()).isEqualTo(
            "{\"seen\":\"Bearer <redacted>\",\"url\":\"/x?apikey=<redacted>\",\"id\":" + token + "}");
    }

    /** #2796: a source that escapes what it writes back escapes the credential too: in JSON, in markup, a quote or not. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "p&ss<w>ord1   | <f>bad p&amp;ss&lt;w&gt;ord1</f>       | <f>bad &lt;redacted&gt;</f>",
        "pa\"ss'word1  | <f>bad pa&quot;ss&apos;word1</f>       | <f>bad &lt;redacted&gt;</f>",
        "pa\"ss'word1  | <f>bad pa&quot;ss&#39;word1</f>        | <f>bad &lt;redacted&gt;</f>",
        "pa\"ss'word1  | <f>bad pa\"ss'word1</f>                 | <f>bad &lt;redacted&gt;</f>",
        "pa\"ss\\word1 | {\"error\":\"bad pa\\\"ss\\\\word1\"}     | {\"error\":\"bad <redacted>\"}",
        "to=ken&v<1>x' | {\"e\":\"bad to\\u003dken\\u0026v\\u003C1\\u003ex\\u0027\"} | {\"e\":\"bad <redacted>\"}",
        "to=ken&v\"1'x9 | <f>bad to=ken&#38;v&#34;1&#x27;x9</f>     | <f>bad &lt;redacted&gt;</f>",
        "to=ken&v\"1'x9 | <f>bad to=ken&#038;v&quot;1&#039;x9</f>   | <f>bad &lt;redacted&gt;</f>",
        "to=ken&v+1/x9 | seen to%3Dken%26v%2b1%2Fx9              | seen <redacted>",
        "motdépasse&9  | {\"e\":\"bad motd\\u00E9passe\\u00269\"}     | {\"e\":\"bad <redacted>\"}",
        "to-ken-v1&    | <f>bad to-ken-v1&amp;</f>               | <f>bad &lt;redacted&gt;</f>",
        "pa\"ss/word1  | {\"error\":\"bad pa\\\"ss\\/word1\"}      | {\"error\":\"bad <redacted>\"}"})
    void a_credential_written_back_escaped_is_replaced(String credential, String body, String redacted) {
        String basic = Base64.getEncoder().encodeToString(("lumnik:" + credential).getBytes(StandardCharsets.UTF_8));
        assertThat(echoed(RestRequest.get("https://erp.example/x").withHeader("Authorization", "Basic " + basic), body)).isEqualTo(redacted);
        assertThat(echoed(RestRequest.get("https://erp.example/x").withHeader("X-API-Key", credential), body)).isEqualTo(redacted);
    }

    /** A short one stands alone after an escape too, and is judged by the length it is written in. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "a&b=c/d | msg=bad%20key%20a%26b%3Dc%2Fd         | msg=bad%20key%20<redacted>",
        "a&b=c/d | keya%26b%3Dc%2Fdx                     | key<redacted>x",
        "k9z     | {\"e\":\"unknown \\u0027k9z\\u0027\"}      | {\"e\":\"unknown \\u0027<redacted>\\u0027\"}",
        "k9z     | {\"e\":\"key:\\nk9z\"}                    | {\"e\":\"key:\\n<redacted>\"}",
        "k9z     | block9z k9zebra 0k9z                  | block9z k9zebra 0k9z"})
    void a_short_credential_is_replaced_where_it_stands_alone(String credential, String body, String redacted) {
        assertThat(echoed(RestRequest.get("https://erp.example/x").withHeader("X-API-Key", credential), body)).isEqualTo(redacted);
    }

    /**
     * One name ends another and its value begins the other's: the longer pair goes whole. A request holds its parameters
     * in no order, another in each JVM: of 26 names, some come after the short one.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "abc123 | abc123xyz | abc123xyz   | abc123",
        "ab     | ab/cd     | ab/cd       | ab",
        "ab     | ab/cd     | ab%2Fcd     | ab",
        "a/b    | a/b/cd    | a%2Fb%2Fcd  | a%2Fb"})
    void a_query_pair_never_cuts_a_longer_one(String shorter, String longer, String longerWritten, String shorterWritten) {
        for (char c = 'a'; c <= 'z'; c++) {
            String name = c + "_token";
            RestRequest signed = RestRequest.get("https://erp.example/x").withQuery("token", shorter).withQuery(name, longer);
            RestResponse page = RestResponse.of(200, Map.of(), "/x?" + name + "=" + longerWritten + "&token=" + shorterWritten);
            assertThat(SecretRedactor.withoutEchoedCredentials(page, signed, () -> true).body())
                .isEqualTo("/x?" + name + "=<redacted>&token=<redacted>");
        }
    }

    /** An error body may write the longer value another way than the pairs are looked for: the shorter pair still leaves none of it. */
    @ParameterizedTest
    @ValueSource(strings = {"ab\\/cd", "ab%2fcd", "ab&#x2F;cd", "ab/cd"})
    void a_query_pair_never_cuts_a_longer_credential_of_an_error_body(String written) {
        RestRequest get = RestRequest.get("https://erp.example/x").withQuery("token", "ab");
        for (RestRequest signed : List.of(get.withQuery("access_token", "ab/cd"), get.withHeader("Cookie", "lang=fr; access_token=ab/cd")))
            assertThat(echoed(signed, "/x?access_token=" + written + "&token=ab")).isEqualTo("/x?access_token=<redacted>&token=<redacted>");
    }

    /** A documented limit: letters and digits are looked for as they are, as JSON, XML and URL encoders leave them. */
    @ParameterizedTest
    @ValueSource(strings = {"\\u006bey-value-1", "&#107;ey-value-1", "&#x6b;ey-value-1", "%6Bey-value-1"})
    void a_letter_written_as_an_escape_is_not_recognised(String written) {
        RestRequest signed = RestRequest.get("https://erp.example/x").withHeader("X-API-Key", "key-value-1");
        assertThat(echoed(signed, "bad key-value-1")).isEqualTo("bad <redacted>");
        assertThat(echoed(signed, "bad " + written)).isEqualTo("bad " + written);
    }

    /** #2810: a page to ingest loses its query credential however the pair is escaped. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "apikey=KEY/12345            | apikey=<redacted>",
        "apikey=KEY%2F12345          | apikey=<redacted>",
        "apikey=KEY\\/12345           | apikey=<redacted>",
        "apikey\\u003dKEY\\u002f12345 | apikey\\u003d<redacted>",
        "apikey&#61;KEY&#x2F;12345   | apikey&#61;<redacted>"})
    void a_page_to_ingest_loses_the_query_credential_of_its_links(String pair, String cleaned) {
        RestRequest signed = RestRequest.get("https://erp.example/x").withQuery("apikey", "KEY/12345");
        RestResponse page = RestResponse.of(200, Map.of(),
            "{\"next\":\"https://erp.example/x?page=2&" + pair + "\"}");
        assertThat(SecretRedactor.withoutEchoedCredentials(page, signed, () -> true).body())
            .isEqualTo("{\"next\":\"https://erp.example/x?page=2&" + cleaned + "\"}");
    }

    /** #2814: the next page is asked without the auth block's own parameter, and with every other as the source wrote it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "https://e/x?page=2&appid=KEY/12345              | https://e/x?page=2",
        "https://e/x?AppId=KEY%2f12345&page=2#top        | https://e/x?page=2",
        "https://e/x?app%69d=KEY%2F12345&page=2          | https://e/x?page=2",
        "https://e/x?appid=KEY/12345                     | https://e/x",
        "https://e/x?appid=***&page=2                    | https://e/x?page=2",
        "https://e/x?AppId=other&page=2                  | https://e/x?AppId=other&page=2",
        "https://e/x?page_appid=KEY/123456               | https://e/x?page_appid=KEY/123456",
        "https://e/x?since_token=abc&appid=KEY/12345     | https://e/x?since_token=abc",
        "https://e/x?cursor=page%3D2%26appid%3DKEY%2F12345 | https://e/x?cursor=page%3D2%26appid%3DKEY%2F12345",
        "https://e/x?q=100%&appid=KEY/12345              | https://e/x?q=100%",
        "https://e/x?filter=type:a;appid=other&page=2    | https://e/x?filter=type:a;appid=other&page=2",
        "https://e/x?a=1;b=2&&c&appid=KEY/12345          | https://e/x?a=1;b=2&&c",
        "https://e/x;v=1/y?page=2                        | https://e/x;v=1/y?page=2",
        "https://e/x                                     | https://e/x"})
    void the_next_page_is_asked_without_the_credential_s_own_parameter(String address, String asked) {
        assertThat(keyed("appid", "KEY/12345").withoutCredential(address)).isEqualTo(asked);
    }

    /** A key may hold what parts an address, which a source that builds its links by hand leaves as it is. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "KEY;12345  | https://e/x?apikey=KEY;12345&page=2",
        "KEY;12345  | https://e/x?page=2&apikey=KEY%3B12345",
        "KEY&12345  | https://e/x?apikey=KEY&12345&page=2",
        "KEY#12345  | https://e/x?ApiKey=KEY#12345&page=2#top",
        "KEY&1/2    | https://e/x?apikey=KEY&1%2F2&page=2",
        "KEY#1/2    | https://e/x?apikey=KEY#1%2F2&page=2",
        "KEY;1/2    | https://e/x?apikey=KEY;1%2f2&page=2",
        "a+b/c 12   | https://e/x?page=2&apikey=a+b%2Fc%2012",
        "a+b/c 12   | https://e/x?page=2&apikey=a%2Bb/c+12"})
    void a_credential_is_known_by_its_value_however_it_is_written(String key, String address) {
        assertThat(keyed("ApiKey", key).withoutCredential(address)).isEqualTo("https://e/x?page=2");
        assertThat(keyed("apikey", key).withoutCredential(address)).isEqualTo("https://e/x?page=2");
    }

    /** Beside a {@code ;}, in the path or inside another parameter, it cannot be taken out: the address is kept nowhere. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "KEY12345  | https://e/x?page=2;apikey=KEY12345",
        "KEY12345  | https://e/x?APIKEY=KEY12345;page=2",
        "demo      | https://e/x?filter=type:a;apikey=demo&page=2",
        "KEY;12345 | https://e/x?page=2;apikey=KEY;12345;a=1",
        "KEY/12345 | https://e/x;apikey=KEY/12345?page=2",
        "KEY12345  | https://e/x?page=2,apikey=KEY12345",
        "KEY12345  | https://e/x?page=2?apikey=KEY12345",
        "KEY12345  | https://e/x;apikey=KEY12345.json?page=2",
        "KEY12345  | https://e/x?page=2;apikey=KEY12345-1",
        "KEY12345  | https://e/x?u=apikey=KEY12345_~",
        "KEY12345  | https://e/x?cursor=page%3D2%3Bapikey=KEY12345",
        "KEY/12345 | https://e/x?cursor=page%3D2%26apikey=KEY%2F12345"})
    void an_address_that_holds_the_credential_elsewhere_is_refused_without_being_told(String key, String address) {
        assertThatThrownBy(() -> keyed("apikey", key).withoutCredential(address)).isInstanceOf(ConnectorException.class)
            .hasMessageContaining("beside a ';'").hasMessageNotContaining(key);
    }

    /** What only begins as the credential, or looks like one, is the source's own: the next page needs it. */
    @ParameterizedTest
    @ValueSource(strings = {"https://e/x?sort_key=demo&page=2", "https://e/x?page=2&sort-key=demo", "https://e/x?sortKey=demo&page=2",
        "https://e/x?sort%5Fkey=demo&page=2", "https://e/x?filter=type:a;sort_key=demo&page=2", "https://e/x;sort.key=demo/y?page=2",
        "https://e/x?sort_key=demo-name&page=2", "https://e/x?monkey=demographic&page=2", "https://e/x?scope=read+items&page=2",
        "https://e/acme-france/x?page=2"})
    void an_address_that_only_looks_like_it_holds_a_credential_is_followed(String address) {
        Received answer = new Received(Map.of(), "", body -> null, RestRequest.get("https://e/x").withCredentialQuery("key", "demo")
            .withHeader("X-Auth-Scope", "read items").withCredentialHeader("X-Tenant", "acme-france"));
        assertThat(answer.withoutCredential(address)).isEqualTo(address);
    }

    /** Its value the key's own, and written as it is where the key would be encoded: another parameter keeps both. */
    @ParameterizedTest
    @ValueSource(strings = {"KEY/12345", "KEY;1/2", "a+b/c"})
    void a_neighbour_that_holds_the_same_value_stays_as_the_source_wrote_it(String key) {
        assertThat(keyed("key", key).withoutCredential("https://e/x?sort_key=" + key + "&key=" + key + "&page=2"))
            .isEqualTo("https://e/x?sort_key=" + key + "&page=2");
    }

    @Test void an_address_that_holds_the_authorization_value_is_refused_too() {
        for (String header : List.of("Authorization", "X-Auth-Token")) {
            Received answer = new Received(Map.of(), "", body -> null, RestRequest.get("https://e/x").withCredentialHeader(header, "Bearer KEY12345"));
            assertThatThrownBy(() -> answer.withoutCredential("https://e/x?page=2&auth=Bearer%20KEY12345")).as(header)
                .isInstanceOf(ConnectorException.class).hasMessageNotContaining("KEY12345");
            assertThat(answer.withoutCredential("https://e/x?page=2")).isEqualTo("https://e/x?page=2");
        }
    }

    private static Received keyed(String name, String key) {
        return new Received(Map.of(), "", body -> null, RestRequest.get("https://e/x").withCredentialQuery(name, key));
    }

    /** #2814: what the manifest declares as a credential is hidden whatever its name, the address of a row in any case. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "/x?appid=KEY12345               | /x?appid=<redacted>",
        "/x?a=1&AppId=KEY12345           | /x?a=1&AppId=<redacted>",
        "/x?a=1\\u0026AppId\\u003dKEY12345 | /x?a=1\\u0026AppId\\u003d<redacted>",
        "/x?a=1&amp;AppId=KEY12345       | /x?a=1&amp;AppId=<redacted>",
        "/x?a=1;APPID=KEY12345           | /x?a=1;APPID=<redacted>",
        "see /x?AppId=KEY12345, or ask   | see /x?AppId=<redacted>, or ask",
        "GET /x?AppId=KEY12345: timeout  | GET /x?AppId=<redacted>: timeout",
        "/x?page_appid=KEY12345          | /x?page_appid=KEY12345",
        "/x?happid=KEY12345              | /x?happid=KEY12345",
        "/x?appid=KEY123456              | /x?appid=KEY123456",
        "/x?sortAppId=KEY12345           | /x?sortAppId=KEY12345",
        "/x?AppId=KEY123456              | /x?AppId=KEY123456",
        "/x?AppId=KEY12345.6             | /x?AppId=KEY12345.6",
        "AppId=KEY12345                  | AppId=KEY12345"})
    void a_declared_parameter_is_hidden_from_a_row_as_an_address_holds_it(String text, String cleaned) {
        RestRequest signed = RestRequest.get("https://e/x").withCredentialQuery("appid", "KEY12345");
        assertThat(SecretRedactor.withoutEchoedCredentials(RestResponse.of(200, Map.of(), "{\"log\":\"" + text + "\"}"), signed,
            () -> true).body()).isEqualTo("{\"log\":\"" + cleaned + "\"}");
    }

    /** A declared header may be named, and its value written, as any business text: only {@code Authorization} has a scheme. */
    @Test void a_declared_header_s_value_stays_in_the_rows_and_leaves_the_sample() {
        RestRequest signed = RestRequest.get("https://e/x").withCredentialHeader("X-Tenant", "ACME France");
        RestResponse page = RestResponse.of(200, Map.of(), "{\"company\":\"ACME France\"}");
        RestResponse cleaned = SecretRedactor.withoutEchoedCredentials(page, signed, () -> true);
        assertThat(cleaned.body()).isEqualTo(page.body());
        assertThat(cleaned.received().sample()).isEqualTo("{\"company\":\"<redacted>\"}");
    }

    @Test void a_link_header_is_kept_whole_for_the_pagination_and_shown_without_the_key() {
        RestResponse page = RestResponse.of(200, Map.of("link", List.of("<https://e/x?page=2&appid=KEY12345>; rel=\"next\"")), "[]");
        RestResponse cleaned = SecretRedactor.withoutEchoedCredentials(page,
            RestRequest.get("https://e/x").withCredentialQuery("appid", "KEY12345"), () -> true);
        assertThat(cleaned.header("Link")).contains("<https://e/x?page=2&appid=%3Credacted%3E>; rel=\"next\"");
        assertThat(cleaned.received().header("Link")).isEqualTo(page.header("Link"));
        assertThat(cleaned.toString()).doesNotContain("KEY12345");
    }

    /** A key is hidden in a row whatever stands around it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "GET /x?apikey=KEY12345+HTTP/1.1 | GET /x?apikey=<redacted>+HTTP/1.1",
        "url%22/x?apikey=KEY12345%22     | url%22/x?apikey=<redacted>%22",
        "/x?apikey=KEY12345/             | /x?apikey=<redacted>/",
        "%20apikey=KEY12345              | %20apikey=<redacted>",
        "[apikey=KEY12345]               | [apikey=<redacted>]",
        "é: «apikey=KEY12345»            | é: «apikey=<redacted>»",
        "tab\\tapikey=KEY12345            | tab\\tapikey=<redacted>",
        "page%3D2%26apikey=KEY12345      | page%3D2%26apikey=<redacted>",
        "apikey=KEY12345-1               | apikey=<redacted>-1"})
    void a_query_credential_is_hidden_in_a_row_whatever_surrounds_it(String text, String cleaned) {
        RestRequest signed = RestRequest.get("https://e/x").withQuery("apikey", "KEY12345");
        assertThat(SecretRedactor.withoutEchoedCredentials(RestResponse.of(200, Map.of(), "{\"log\":\"" + text + "\"}"), signed,
            () -> true).body()).isEqualTo("{\"log\":\"" + cleaned + "\"}");
    }

    /**
     * A row keeps a neighbour whose name only ends as the credential's, the same value included, and a longer value (review of
     * #2818). What is shown and never ingested loses the value under any name.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/x?sort_key=demo", "/x?sort-key=demo", "/x?sort.key=demo", "/x?$key=demo", "/x?sort%5Fkey=demo", "/x?sort\\u005fkey=demo",
        "/x?clékey=demo", "monkey=demo", "/x?a=1;sort_key=demo&b=2", "/x?key=demographic", "/x?key=demo-name"})
    void a_row_keeps_a_neighbour_of_the_credential(String text) {
        RestRequest signed = RestRequest.get("https://e/x").withCredentialQuery("key", "demo");
        String body = "{\"self\":\"" + text + "\"}";
        RestResponse page = SecretRedactor.withoutEchoedCredentials(RestResponse.of(200, Map.of(), body), signed, () -> true);
        assertThat(page.body()).isEqualTo(body);
        if (!text.contains("demographic")) assertThat(page.received().sample()).contains("<redacted>").doesNotContain("demo");
    }

    /** After a JSON escape as elsewhere; a name in another case may be another parameter's, and its row is not altered. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "x?sortApikey=k9z          | x?sortApikey=k9z",
        "x?page=2\\u0026apikey=k9z  | x?page=2\\u0026apikey=<redacted>",
        "seen\\napikey=k9z,page=2   | seen\\napikey=<redacted>,page=2"})
    void a_short_query_credential_is_hidden_too(String text, String cleaned) {
        RestRequest signed = RestRequest.get("https://e/x").withQuery("apikey", "k9z");
        assertThat(SecretRedactor.withoutEchoedCredentials(RestResponse.of(200, Map.of(), "{\"next\":\"" + text + "\"}"), signed,
            () -> true).body()).isEqualTo("{\"next\":\"" + cleaned + "\"}");
    }

    /** What the source sent is kept apart for the cursor's sake: no print of the response shows it. */
    @Test void a_cleaned_response_does_not_print_what_was_received() {
        RestRequest signed = RestRequest.get("https://e/x").withQuery("apikey", "KEY12345");
        RestResponse page = RestResponse.of(200, Map.of(), "{\"self\":\"x?apikey=KEY12345\"}");
        RestResponse cleaned = SecretRedactor.withoutEchoedCredentials(page, signed, () -> true);
        assertThat(cleaned.received().json()).isEqualTo(page.json());
        assertThat(cleaned.toString()).doesNotContain("KEY12345");
    }

    /** A documented limit: the pair is the text of another parameter, which could not be sent back without it. */
    @Test void a_query_credential_inside_another_parameter_s_value_stays_in_a_page_to_ingest() {
        RestRequest signed = RestRequest.get("https://erp.example/x").withQuery("apikey", "KEY12345");
        String page = "{\"next\":\"https://erp.example/x?cursor=page%3D2%26apikey%3DKEY12345\"}";
        assertThat(SecretRedactor.withoutEchoedCredentials(RestResponse.of(200, Map.of(), page), signed, () -> true).body()).isEqualTo(page);
        assertThat(echoed(signed, page)).doesNotContain("KEY12345");
    }

    /** The whole Authorization value goes from a body to ingest too, escaped or not. */
    @Test void an_escaped_authorization_value_goes_from_a_body_to_ingest_too() {
        RestRequest signed = RestRequest.get("https://erp.example/x").withHeader("Authorization", "Token a&b\"c-value");
        assertThat(SecretRedactor.withoutEchoedCredentials(RestResponse.of(200, Map.of(), "<s>Token a&amp;b&quot;c-value</s>"), signed,
            () -> true).body()).isEqualTo("<s>Token &lt;redacted&gt;</s>");
    }

    @Test void an_error_body_loses_the_bare_value_too_a_short_one_where_it_stands_alone() {
        RestRequest signed = RestRequest.get("https://erp.example/x").withHeader("X-API-Key", "k9z");
        assertThat(echoed(signed, "{\"error\":\"unknown key k9z\",\"hint\":\"k9zz\"}"))
            .isEqualTo("{\"error\":\"unknown key <redacted>\",\"hint\":\"k9zz\"}");
    }

    @Test void an_untouched_body_keeps_its_response() {
        RestRequest signed = RestRequest.get("https://erp.example/x").withHeader("X-API-Key", "abc");
        RestResponse resp = RestResponse.of(200, Map.of(), "{\"name\":\"abcdef\"}");
        RestResponse kept = SecretRedactor.withoutEchoedCredentials(resp, signed, () -> true);
        assertThat(kept.body()).isEqualTo(resp.body());
        assertThat(kept.json()).as("not read again").isSameAs(resp.json());
    }

    /** #2694: the answer costs a parse of the page: asked once when the body repeats a bare value, never otherwise. */
    @Test void whether_the_body_is_data_is_asked_only_when_it_repeats_a_bare_credential() {
        RestRequest signed = RestRequest.get("https://erp.example/x").withHeader("Authorization", "Bearer the-token-value");
        int[] asked = {0};
        BooleanSupplier ingestible = () -> ++asked[0] > 0;
        for (String body : List.of("{\"id\":1}", "{\"seen\":\"Bearer the-token-value\"}", ""))
            SecretRedactor.withoutEchoedCredentials(RestResponse.of(200, Map.of(), body), signed, ingestible);
        assertThat(asked[0]).as("no body repeats the value alone").isZero();
        SecretRedactor.withoutEchoedCredentials(RestResponse.of(200, Map.of(), "{\"next\":\"/x?page=2&apikey=KEY12345\"}"),
            RestRequest.get("https://erp.example/x").withQuery("apikey", "KEY12345"), ingestible);
        assertThat(asked[0]).as("nor does a link to the next page").isZero();

        String bare = "{\"seen\":\"the-token-value\"}";
        assertThat(SecretRedactor.withoutEchoedCredentials(RestResponse.of(200, Map.of(), bare), signed, ingestible).body())
            .isEqualTo(bare);
        assertThat(asked[0]).isEqualTo(1);
    }

    @Test void the_marker_in_an_xml_body_is_text_so_the_body_still_parses() {
        // #1395: "<redacted>" is a tag — a SOAP page that echoed the bearer no longer parsed, and a Fault was no
        // longer read as one. In markup the marker is escaped, and parses back to the same text.
        RestRequest signed = RestRequest.get("https://erp.example/eai").withHeader("Authorization", "Bearer ab/cd+ef==gh");
        String page = "<Envelope><Body><Out><Seen>Bearer ab/cd+ef==gh</Seen></Out></Body></Envelope>";
        String fault = "<Envelope><Body><Fault><faultstring>denied ab/cd+ef==gh</faultstring></Fault></Body></Envelope>";

        String ingested = SecretRedactor.withoutEchoedCredentials(RestResponse.of(200, Map.of(), page), signed, () -> true).body();
        assertThat(XmlBodyParser.strippedTree(ingested).path("Body").path("Out").path("Seen").asText())
            .isEqualTo("Bearer <redacted>");
        assertThat(XmlBodyParser.strippedTree(echoed(signed, fault)).path("Body").path("Fault").path("faultstring").asText())
            .isEqualTo("denied <redacted>");
        assertThat(echoed(signed, "\uFEFF\n" + fault)).contains("denied &lt;redacted&gt;");   // a BOM, a blank line first
    }

    /** #1641: under scheme Token, the bare token — what a source echoes — is what gets redacted, not "Token <key>". */
    @Test void a_token_scheme_credential_is_redacted_by_its_bare_value() {
        RestRequest signed = RestRequest.get("https://x").withHeader("Authorization", "Token 0123456789abcdef");
        assertTrue(SecretRedactor.bare(signed).contains(new SecretRedactor.Echo("", "0123456789abcdef")), () -> "bare token found: " + SecretRedactor.bare(signed));
    }

    @Test void a_scheme_word_starts_with_a_letter() {
        assertTrue(SecretRedactor.isSchemeWord("Token"));
        assertFalse(SecretRedactor.isSchemeWord("1abc"));
        assertFalse(SecretRedactor.isSchemeWord("-x"));
    }
}

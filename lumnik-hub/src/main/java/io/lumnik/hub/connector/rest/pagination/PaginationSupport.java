package io.lumnik.hub.connector.rest.pagination;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.RestResponse;
import io.lumnik.hub.connector.rest.Urls;
import io.lumnik.hub.connector.rest.auth.Received;
import io.lumnik.hub.connector.rest.auth.SecretRedactor;
import io.lumnik.hub.json.JsonNodes;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared bits the pagination strategies all need: extracting the item list from a response body via
 * {@code response_path}, and building the first request to {@code base_url + path}. Keeps the strategies
 * free of the boilerplate they otherwise copy verbatim.
 */
public final class PaginationSupport {

    private PaginationSupport() {}

    /**
     * The rows at {@code responsePath} as a list of maps; empty when the path is absent or not a list. A row that is no object
     * is refused, by its type, never its value (#2871). A {@code null} stays one: GraphQL answers it for a row the caller may
     * not see, the page's size counts it, and the writer keeps it as a dead letter.
     */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> items(JsonNode json, String responsePath) {
        Object items = JsonPathExtractor.read(json, responsePath);
        if (!(items instanceof List<?> rows)) return List.of();
        for (Object row : rows) {
            if (row != null && !(row instanceof Map<?, ?>))
                throw new ConnectorException("pagination.response_path must read a list of objects: one of its items is "
                    + JsonNodes.typeOf(row));
        }
        return (List<Map<String, Object>>) (List<?>) rows;
    }

    /**
     * What is wrong with the first page's rows, or {@code null} when nothing is (#1806): {@code response_path} reads
     * nothing (a preset applied to an API that spells the field otherwise), or reads something that is not a list.
     * A list that is empty is a source that is really empty, and passes. Named by its key and JSON type, never by its
     * value. Blank {@code responsePath} means none is named, so there is nothing to check.
     */
    public static String firstPageRefusal(JsonNode json, String responsePath) {
        if (optional(responsePath) == null) return null;
        Object rows = JsonPathExtractor.read(json, responsePath);
        if (rows == null) {
            return "pagination.response_path reads nothing on the first page — check it against the source's answer"
                + " (or use the source's preset)";
        }
        return rows instanceof List<?> ? null : notAList(rows);
    }

    /** What is wrong with {@code rows}, read where {@code response_path} says, when it is no list: its type, never its value. */
    public static String notAList(Object rows) {
        return "pagination.response_path must read a list, not " + JsonNodes.typeOf(rows);
    }

    /** What a page of {@code items} rows says when {@code asked} were; empty when it is a full or an empty one. */
    static String shortPage(int items, int asked, String word) {
        return items == 0 || items >= asked ? ""
            : items + " items for a " + word + " of " + asked + ": the source has no more, or it caps the " + word;
    }

    /**
     * The row count a source publishes at {@code totalPath} — the witness a run is measured against
     * once its pagination ends. Empty when the manifest names no path, and empty when the path is
     * there but the body does not carry it: an absent count read as 0 would refuse every run.
     *
     * <p>Spelled once because three strategies consume it (offset, page, body-link) and a rule
     * written three times is a rule that can disagree with itself.
     */
    public static OptionalLong declaredItems(JsonNode json, String totalPath) {
        // Blank counts as unset, the way an optional path key already does one class over
        // (PagePaginationStrategy's size_param). A templated manifest or a YAML default leaves
        // `total_path: ""` behind meaning "none named"; compiling it instead throws and fails every
        // run of an endpoint whose only sin is an empty optional field.
        if (optional(totalPath) == null) return OptionalLong.empty();
        Long total = number(json, totalPath, "total_path");
        return total == null ? OptionalLong.empty() : OptionalLong.of(total);
    }

    /**
     * The row count a source publishes, from the response header {@code totalHeader} when one is named (#1632: Gitea,
     * GitLab, WordPress put it there), else from the body at {@code totalPath}. A header the response does not carry
     * is no witness; one that is not a row count (text, a negative) is refused by its key, never its value.
     */
    public static OptionalLong declaredItems(RestResponse resp, String totalPath, String totalHeader) {
        if (optional(totalHeader) == null) return declaredItems(resp.json(), totalPath);
        String text = resp.header(totalHeader).map(String::strip).orElse(null);
        if (Text.blank(text)) return OptionalLong.empty();
        Matcher m = HEADER_COUNT.matcher(text);
        if (!m.matches()) {
            throw new ConnectorException("pagination.total_header must read a row count: a whole number from 0,"
                + " or the total of a range (items 0-19/57)");
        }
        return OptionalLong.of(Long.parseLong(m.group(1) != null ? m.group(1) : m.group(2)));
    }

    /**
     * A row count: never negative, never an exponent to expand (#1090). In a header it is the number alone, or the
     * total of a range, {@code <unit> <first>-<last>/<total>}, the span possibly {@code *} (RFC 9110 § 14.4; the Domino Data
     * Service sends {@code items 0-19/57}, #1866). A range whose total is {@code *} is unknown, so no count,
     * and a {@code bytes} range counts bytes, not rows.
     */
    private static final Pattern HEADER_COUNT =
        Pattern.compile("(\\d{1,18})|(?!bytes\\s)\\S+\\s+(?:\\d{1,18}-\\d{1,18}|\\*)/(\\d{1,18})",
            Pattern.CASE_INSENSITIVE);

    /** The flag at {@code path}, as the body's own language writes one: {@link #flag(JsonNode, String, String)} or {@link #xmlFlag}. */
    static Boolean flag(RestResponse resp, String path, String key) {
        return resp.xml() ? xmlFlag(resp.json(), path, key) : flag(resp.json(), path, key);
    }

    /**
     * A pagination flag at {@code path}: {@code true}, {@code false}, or {@code null} when the body does not carry it.
     * Anything else is refused by its key and its JSON type, never its value — the value may be a token.
     */
    static Boolean flag(JsonNode json, String path, String key) {
        Object v = one(JsonPathExtractor.read(json, path), key);
        if (v == null || v instanceof Boolean) return (Boolean) v;
        throw new ConnectorException("pagination." + key + " must read a boolean, not " + JsonNodes.typeOf(v));
    }

    /**
     * A {@link #flag} written in XML, which carries no types: {@code true} or {@code false} as a text, or XML Schema's other
     * spelling, {@code 1} and {@code 0} (#2887). {@code null} when it is absent or empty; any other is refused.
     */
    public static Boolean xmlFlag(JsonNode json, String path, String key) {
        Object v = one(JsonPathExtractor.read(json, path), key);
        if (v == null) return null;
        return switch (v.toString().strip().toLowerCase(Locale.ROOT)) {
            case "" -> null;
            case "true", "1" -> true;
            case "false", "0" -> false;
            default -> throw new ConnectorException("pagination." + key + " must read true, false, 1 or 0: it reads "
                + JsonNodes.typeOf(v) + " that is none of them");
        };
    }

    /**
     * The cursor that carries the read to the next page, or {@code null} when there is none: absent, blank, or an empty
     * slice ({@code $.data[-1:].id} on an empty page).
     */
    static String next(JsonNode json, String path, String key) {
        Object v = one(JsonPathExtractor.read(json, path), key);
        return v == null || String.valueOf(v).isBlank() ? null : String.valueOf(v);
    }

    /**
     * The cursor at {@code cursorPath}, as {@link #next}, as the source wrote it. One that repeats the credential is refused:
     * sent back whole it would be kept in the run's position, and without it, it is another cursor (#2810).
     */
    static String cursor(RestResponse resp, String cursorPath) {
        String cursor = asWritten(resp, json -> next(json, cursorPath, "cursor_path"));
        if (cursor == null || !resp.received().credentialIn(cursor)) return cursor;
        throw new ConnectorException("pagination.cursor_path reads a cursor that repeats the request's credential, which the hub"
            + " hides: it cannot be sent back — if it is the next page's address, use body-link");
    }

    /**
     * What {@code reading} finds in the answer as the source sent it. The page is read again only where something may be
     * hidden in what it found: the marker is there, and the source may have written it itself.
     */
    private static String asWritten(RestResponse resp, Function<JsonNode, String> reading) {
        String shown = reading.apply(resp.json());
        return shown == null || !shown.contains(SecretRedactor.REDACTED) ? shown : reading.apply(resp.received().json());
    }

    /**
     * The next page's URL at {@code path} (body-link), or {@code null} on the last page. A link is a string, or a link
     * object carrying it as {@code href} — JSON:API allows both, Drupal writes the object, HAL always does (#1638).
     * Anything else is refused by its key and JSON type, never its value: turned into text, a map became {@code {href=…}}.
     */
    static String nextLink(RestResponse resp, String path) {
        return asWritten(resp, json -> nextLink(json, path));
    }

    private static String nextLink(JsonNode json, String path) {
        Object v = one(JsonPathExtractor.read(json, path), "link_path");
        if (v instanceof Map<?, ?> link && link.containsKey("href")
                && (link.get("href") == null || link.get("href") instanceof CharSequence)) {
            v = link.get("href");
        }
        if (v == null || v instanceof CharSequence) return v == null || v.toString().isBlank() ? null : v.toString();
        throw new ConnectorException("pagination.link_path must read a URL or a link object with href, not "
            + JsonNodes.typeOf(v));
    }

    /**
     * The request to the next page's address, read from the source's answer: untrusted, so vetted before it is followed
     * (SSRF). The declared headers, set on the first request only, and a query parameter the address lacks go with it; one
     * it carries is not sent twice (#1633). The credential's own parameter is taken out ({@link Received#withoutCredential}):
     * the page is signed anew, and the resume cursor keeps the address without it (#2810). So is a {@code #fragment}, which
     * would take the signed parameters with it.
     */
    static RestRequest follow(String link, RestResponse from, RestRequest current) {
        String address = from.received().withoutCredential(link);
        return current.following(PaginationUrlGuard.vet(address, current.url()));
    }

    /**
     * A count at {@code path} — a number, or the digits of one sent as text, as legacy APIs do — or {@code null} when
     * the body does not carry it. Anything else is refused by its key and JSON type, never its value.
     */
    public static Long number(JsonNode json, String path, String key) {
        Object v = one(JsonPathExtractor.read(json, path), key);
        if (v == null || v instanceof Number) return v == null ? null : ((Number) v).longValue();
        if (v instanceof CharSequence text && text.toString().strip().matches("-?\\d{1,18}")) {
            return Long.parseLong(text.toString().strip());
        }
        throw new ConnectorException("pagination." + key + " must read a number, not " + JsonNodes.typeOf(v));
    }

    /**
     * One value from a path: a list counts only when it holds at most one — a slice like {@code [-1:]}. Several
     * values (a deep scan reaching nested connections, a filter) are refused rather than one picked: a nested
     * cursor followed past the outer end reads pages that are not this endpoint's.
     */
    private static Object one(Object v, String key) {
        if (!(v instanceof List<?> l)) return v;
        if (l.size() > 1) throw new ConnectorException("pagination." + key + " must read one value, not " + l.size());
        return l.isEmpty() ? null : l.get(0);
    }

    /**
     * The cursor of a page whose flag said "more" (cursor and relay): one is owed, so none is refused — stopping
     * there would end the run complete with the rest of the source never read.
     */
    static String cursorWhileMore(RestResponse resp, String cursorPath) {
        String cursor = cursor(resp, cursorPath);
        if (cursor == null) throw new ConnectorException("pagination.has_more_path says more pages, but cursor_path reads no cursor");
        return cursor;
    }

    /** An optional config value: a blank one means none, as an absent one does (a templated manifest leaves {@code ""}). */
    public static String optional(String value) {
        return Text.blank(value) ? null : value;
    }

    /**
     * The first request: the endpoint's declared method (GET when none) to {@code base_url + path} (one-slash join),
     * or the null-cfg sentinel. The pages that follow are built from it, so they keep the method (#2114). A read sends
     * GET or POST only: the apply refuses the others, and a row stored otherwise (by the endpoint update door, or
     * before) is refused here, before anything reaches the source.
     */
    public static RestRequest baseRequest(EndpointConfig cfg) {
        if (cfg == null) return RestRequest.get("about:blank");
        String method = Text.blank(cfg.method()) ? "GET" : cfg.method();
        if (!method.equals("GET") && !method.equals("POST")) {
            throw new ConnectorException("endpoint method must be GET or POST: a read never sends another");
        }
        RestRequest req = new RestRequest(method, Urls.join(cfg.baseUrl(), cfg.path()), Map.of(), Map.of(), null);
        Object body = cfg.raw() == null ? null : cfg.raw().get(BODY);
        if (body == null) return req;
        // A body on a GET is not sent by every server or proxy: refused, so a manifest never believes it is (#2121).
        if (!(body instanceof Map<?, ?>) || method.equals("GET")) {
            throw new ConnectorException("endpoint body must be an object, sent with method POST");
        }
        try {
            return req.withBody(JSON.writeValueAsString(body));   // its Content-Type: withJsonContentType
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("endpoint body could not be written as JSON", e);
        }
    }

    /** {@code param_binding: body} (#2121): offset and page write their values into the JSON body, not the query. */
    public static boolean bindsInBody(Map<String, String> c) {
        String binding = c.getOrDefault(PARAM_BINDING, "query");
        if (!binding.equals("query") && !binding.equals(BODY)) {
            throw new ConfigValidationException("param_binding must be query or body");
        }
        return binding.equals(BODY);
    }

    /**
     * A JSON object body goes out as {@code application/json}: the JDK client sets no Content-Type (#2121). Called
     * after the declared headers, on the first request and a resumed one, so a declared Content-Type, in any case,
     * wins; the next pages carry the headers on. A SOAP envelope or a form is not a JSON object, and is left alone.
     */
    public static RestRequest withJsonContentType(RestRequest req) {
        if (Text.blank(req.body()) || !req.body().stripLeading().startsWith("{")) return req;
        if (req.headers().keySet().stream().anyMatch("Content-Type"::equalsIgnoreCase)) return req;
        return req.withHeader("Content-Type", "application/json");
    }

    /** The request with each of {@code numbers} set as a top-level number of its JSON body. */
    public static RestRequest withBodyNumbers(RestRequest req, Map<String, Long> numbers) {
        // A GET sends no body: the page would never reach the API, and every page would be the first.
        if (req.method().equals("GET")) throw new ConnectorException("param_binding body needs method POST");
        ObjectNode root = bodyObject(req);
        numbers.forEach(root::put);
        try {
            return req.withBody(JSON.writeValueAsString(root));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("request body could not be written as JSON", e);
        }
    }

    /** The top-level number {@code key} of the request's JSON body, {@code fallback} when absent. */
    public static int bodyNumber(RestRequest req, String key, int fallback) {
        JsonNode v = bodyObject(req).get(key);
        return v == null || !v.canConvertToInt() ? fallback : v.asInt();
    }

    private static ObjectNode bodyObject(RestRequest req) {
        if (Text.blank(req.body())) return JSON.createObjectNode();
        try {
            if (JSON.readTree(req.body()) instanceof ObjectNode root) return root;
        } catch (JsonProcessingException notJson) {
            // falls through to the refusal
        }
        throw new ConnectorException("param_binding body needs the request body to be a JSON object");
    }

    private static final String BODY = "body";
    private static final String PARAM_BINDING = "param_binding";
    private static final ObjectMapper JSON = Mappers.reading().build();
}

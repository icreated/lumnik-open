package io.lumnik.hub.connector.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.auth.Received;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @param body       the body, without the credential the source repeated in it ({@code SecretRedactor})
 * @param received   the answer as the source sent it, which the pagination reads the next page's address from
 * @param unreadable why its bytes are no text to read rows from ({@link AnswerText}), null when they are
 * @param xml        its body was read as XML, where every value is a text
 */
public record RestResponse(int status, Map<String,List<String>> headers, String body, JsonNode json, Received received,
                           String unreadable, boolean xml) {

    /** One whose body is not read as XML, or not yet. */
    public RestResponse(int status, Map<String,List<String>> headers, String body, JsonNode json, Received received, String unreadable) {
        this(status, headers, body, json, received, unreadable, false);
    }

    /** One JSON value, whole: a second one glued behind it was dropped with the rows it held (#2871). */
    private static final ObjectMapper M = Mappers.strict().build();

    public static RestResponse of(int status, Map<String,List<String>> headers, String body) {
        return new RestResponse(status, headers == null ? Map.of() : headers, body, asJson(body));
    }

    /** What the wire brought. */
    static RestResponse of(int status, Map<String, List<String>> headers, AnswerText answer) {
        RestResponse read = of(status, headers, answer.text());
        return new RestResponse(status, read.headers, read.body, read.json, read.received, answer.unreadable());
    }

    /**
     * Refuses an answer whose text lost a letter, before a row is read off it. Asked once the status is a success
     * ({@link ResponseStatusGuard}): an error page is told by its status, whatever it is written in.
     */
    public void requireReadable() {
        if (unreadable != null) throw new ConnectorException(unreadable);
    }

    /** A body that is not JSON is an empty object: {@code JsonBodyParser} refuses it. */
    public static JsonNode asJson(String body) {
        try { return Text.present(body) ? M.readTree(body) : M.createObjectNode(); }
        catch (Exception e) { return M.createObjectNode(); }
    }

    /** One nothing was hidden in. */
    public RestResponse(int status, Map<String,List<String>> headers, String body, JsonNode json) {
        this(status, headers, body, json, new Received(headers, body, RestResponse::asJson, null), null);
    }

    /** This response, its XML body read by {@code reading}. */
    public RestResponse withXml(Function<String, JsonNode> reading) {
        return new RestResponse(status, headers, body, reading.apply(body), received.readBy(reading), unreadable, true);
    }

    public Optional<String> header(String name) { return header(headers, name); }

    public static Optional<String> header(Map<String,List<String>> headers, String name) {
        return headers.entrySet().stream()
            .filter(e -> e.getKey().equalsIgnoreCase(name))
            .findFirst()
            .map(e -> e.getValue().isEmpty() ? null : e.getValue().get(0));
    }

    /**
     * {@code Content-Type …} as a refusal names it — the header is the source's text too (#2683): a media type and a
     * charset the hub knows ({@link #MEDIA_TYPES}, {@link #CHARSETS}) are said in their canonical spelling; any other has
     * a generic label, and nothing else in the header is said.
     */
    public String contentTypeLabel() {
        return header("Content-Type").map(RestResponse::mediaType).orElse("no Content-Type");
    }

    private static String mediaType(String header) {
        Matcher type = MEDIA_TYPE.matcher(header);
        if (!type.lookingAt() || !MEDIA_TYPES.contains(type.group(1).toLowerCase(Locale.ROOT))) return "an unrecognised Content-Type";
        String known = type.group(1).toLowerCase(Locale.ROOT);
        return "Content-Type " + known + charsetIn(header).map(charset -> charset.toLowerCase(Locale.ROOT))
            .map(cs -> CHARSETS.contains(cs) ? ";charset=" + cs : " with an unrecognised charset").orElse("");
    }

    /** The {@code charset} a Content-Type names, as written. */
    static Optional<String> charsetIn(String contentType) {
        Matcher charset = CHARSET.matcher(contentType);
        return charset.find() ? Optional.of(charset.group(1)) : Optional.empty();
    }

    /** A media type, {@code type/subtype}, then the header's end or its parameters (RFC 9110 §8.3). */
    private static final Pattern MEDIA_TYPE = Pattern.compile("\\s*([A-Za-z0-9!#$&^_.+-]{1,64}/[A-Za-z0-9!#$&^_.+-]{1,64})\\s*(?:;|$)");
    /** Its {@code charset} parameter, a token. */
    private static final Pattern CHARSET =
        Pattern.compile(";\\s*charset\\s*=\\s*\"?([A-Za-z0-9._:-]{1,40})\"?\\s*(?:;|$)", Pattern.CASE_INSENSITIVE);

    /** The media types an API answers with, and the pages a proxy or a login wall answers with instead. */
    private static final Set<String> MEDIA_TYPES = Set.of(
        "application/json", "application/problem+json", "application/hal+json", "application/ld+json",
        "application/vnd.api+json", "application/graphql-response+json", "application/x-ndjson", "application/xml",
        "application/problem+xml", "application/soap+xml", "application/atom+xml", "application/rss+xml",
        "application/xhtml+xml", "text/xml", "text/html", "text/plain", "text/csv", "application/yaml", "text/yaml",
        "application/x-yaml", "application/javascript", "text/javascript", "application/x-www-form-urlencoded",
        "multipart/form-data", "application/octet-stream", "application/pdf", "application/zip", "application/gzip");
    /** The charsets the IANA names for the text a web API sends. */
    private static final Set<String> CHARSETS = Set.of(
        "utf-8", "utf-16", "utf-16be", "utf-16le", "us-ascii", "iso-8859-1", "iso-8859-15", "windows-1252");
}

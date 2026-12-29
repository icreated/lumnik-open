package io.lumnik.hub.connector.rest.auth;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.RestResponse;
import io.lumnik.hub.connector.rest.Urls;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * An answer as the source sent it, the credential it may repeat included, and the request it answers (#2814). The rest of
 * the hub reads a {@code RestResponse}, where that credential is hidden; the pagination reads here what it sends back to
 * the source, and leaves out the one parameter the auth block added. No print of it shows anything.
 */
public final class Received {
    private final Map<String, List<String>> headers;
    private final String body;
    private final Function<String, JsonNode> reading;
    private final RestRequest signed;

    /** @param signed the request answered, null when it is not known: then nothing is a credential */
    public Received(Map<String, List<String>> headers, String body, Function<String, JsonNode> reading, RestRequest signed) {
        this.headers = headers;
        this.body = body;
        this.reading = reading;
        this.signed = signed;
    }

    Received answering(RestRequest request) {
        return new Received(headers, body, reading, request);
    }

    /** This answer, its body read by {@code other}. */
    public Received readBy(Function<String, JsonNode> other) {
        return new Received(headers, body, other, signed);
    }

    /** The first value of a header, its name in any case. */
    public Optional<String> header(String name) { return RestResponse.header(headers, name); }

    /** Read anew each time: a tree weighs several times its text, and few pages are asked for it. */
    public JsonNode json() { return reading.apply(body); }

    /** Whether {@code text}, read from this answer, repeats what signs the request: a parameter that only looks like it does not. */
    public boolean credentialIn(String text) {
        return signed != null && SecretRedactor.signatureIn(text, signed);
    }

    /** The body as it may be shown, and never ingested: without any value of the credentials. */
    public String sample() {
        return signed == null || body == null ? body : SecretRedactor.withoutValues(body, signed);
    }

    /**
     * An address of this answer, as the next request asks it: without a fragment, which no request sends, and without the
     * parameter the auth block added, which signs that request too. It is the one of that name, or one whose name differs by
     * its case and whose value is the credential; every other keeps the source's own writing. An address that holds the
     * credential elsewhere is refused before anything keeps it: beside a {@code ;}, only the source knows whether it parts
     * two parameters or belongs to a value; in its path or in another parameter, the next page may need what holds it.
     */
    public String withoutCredential(String address) {
        String out = address;
        for (String name : signed == null ? List.<String>of() : signed.credentialParams()) {
            String value = signed.queryParams().get(name);
            if (value != null) out = without(out, name, value);
        }
        out = out.replaceFirst("#.*", "");
        if (credentialIn(out)) {
            throw new ConnectorException("Refusing to follow a pagination URL read from the source: it repeats the credential"
                + " where the hub cannot take it out (beside a ';', in the path or inside another parameter), so it is not kept"
                + " — ask the source to leave it out, or use page, offset or cursor pagination");
        }
        return out;
    }

    private static String without(String address, String name, String value) {
        // A key that holds what separates an address (&, #, ;) and is written as it is: encoded first, it stays one piece.
        String whole = Pattern.compile(SecretRedactor.NAME_STARTS + "(?i:(" + Pattern.quote(name) + "=))" + SecretRedactor.anyWriting(value) + "(?=[&#;]|$)").matcher(address)
            .replaceAll("$1" + Matcher.quoteReplacement(URLEncoder.encode(value, StandardCharsets.UTF_8)));
        int hash = whole.indexOf('#');
        String asked = hash < 0 ? whole : whole.substring(0, hash);
        int at = asked.indexOf('?');
        if (at < 0) return asked;
        String kept = Arrays.stream(asked.substring(at + 1).split("&", -1))
            .filter(param -> param.indexOf(';') >= 0 || !isOwn(param, name, value)).collect(Collectors.joining("&"));
        return asked.substring(0, at) + (kept.isEmpty() ? "" : "?" + kept);
    }

    private static boolean isOwn(String param, String name, String value) {
        String named = Urls.paramName(param);
        if (named.equals(name)) return true;
        String written = param.substring(param.indexOf('=') + 1);
        // a + is a space where a form was encoded, and itself elsewhere
        return named.equalsIgnoreCase(name) && (Urls.decoded(written).equals(value)
            || Urls.decoded(written.replace("+", "%2B")).equals(value));
    }

    @Override public String toString() { return "Received[" + SecretRedactor.REDACTED + "]"; }
}

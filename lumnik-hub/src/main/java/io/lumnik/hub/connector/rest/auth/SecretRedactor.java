package io.lumnik.hub.connector.rest.auth;

import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.RestResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SecretRedactor {
    private static final Pattern SECRET = Pattern.compile("(?i).*(key|token|secret|password|auth|cookie).*");
    /** The scheme word of an Authorization value: {@code Bearer}, {@code Basic}, … */
    private static final Pattern SCHEME = Pattern.compile("[A-Za-z][A-Za-z0-9_-]*");
    /**
     * Below this length a bare value in a body that is not ingested is replaced only where it stands alone, so a
     * pre-flight's sample stays readable; oauth2 refuses a token this short ({@code OAuth2Grant}).
     */
    static final int MIN_LENGTH = 8;
    /** What is written in place of a credential. */
    public static final String REDACTED = "<redacted>";
    /** The marker in markup, where {@code <redacted>} would be a tag; a parser reads it back as {@link #REDACTED}. */
    private static final String REDACTED_MARKUP = "&lt;redacted&gt;";
    /** The marker in an address of a {@code Link} header, which {@code <} and {@code >} surround. */
    private static final String REDACTED_ADDRESS = "%3Credacted%3E";

    private SecretRedactor() {}

    /**
     * Whether {@code word} is an Authorization scheme this redactor recognises — the one definition the validator's
     * {@code auth.scheme} check reads too (#1641): a scheme it would not recognise leaves "scheme key" as one value,
     * and a source echoing the bare key would escape redaction.
     */
    public static boolean isSchemeWord(String word) {
        return word != null && SCHEME.matcher(word).matches();
    }

    /** Whether a header of this name looks like it carries a credential: all a read door has, of one the manifest does not declare. */
    public static boolean isSecretHeaderName(String name) {
        return name != null && SECRET.matcher(name).matches();
    }

    public static String redactHeader(String name, String value) {
        if (!SECRET.matcher(name).matches()) return value;
        if (value != null && value.startsWith("Bearer ")) return "Bearer <redacted>";
        if (value != null && value.startsWith("Basic "))  return "Basic <redacted>";
        return "<redacted>";
    }

    /**
     * {@code received} without the credentials {@code signed} carried, wherever its body or its {@code Link} header
     * repeats them — a 401 or a GraphQL error that echoes the Authorization header, a debug page that prints its query
     * (#1393 security review). Applied where a data-plane response is born ({@code RestHttpClient.exchange}), so the validators,
     * the retries, a pre-flight's sample and the ingested rows all see the same body; a run's failure text quotes none
     * of it (#2683). What the source sent is kept beside it, for the pagination alone ({@link Received}).
     *
     * <p>A credential is what the manifest declares as one ({@link RestRequest#credentialHeaders}, {@link
     * RestRequest#credentialParams}, #2814), and a header or a parameter whose name looks like one ({@link #SECRET}).
     *
     * <p>No length tells a bare credential from a value of the rows: a token {@code 12345678} and a
     * {@code "customer_id":12345678} are the same text (#1394 reviews). So a body to ingest — a 2xx its validator
     * accepts — loses only the structured forms, which no row writes: the whole {@code Authorization} value
     * ({@code Bearer …} → {@code Bearer <redacted>}) and a query's {@code name=value}. Its data is never rewritten.
     * A body that is not ingested — not 2xx, or refused by its validator (a GraphQL {@code errors}, a SOAP Fault) —
     * loses the bare value too: as sent, JSON-escaped ({@code \/}) and URL-encoded, a Basic pair decoded as well,
     * one under {@link #MIN_LENGTH} characters where it stands alone. In a markup body (XML, a SOAP envelope, an HTML
     * page) the marker is written {@code &lt;redacted&gt;}, which a parser reads back as {@code <redacted>}: the
     * body stays well-formed. The body is read again only when something was replaced in it.
     *
     * @param ingestible whether the body is one to ingest: asked only when it repeats a bare value, which few do. The
     *                   answer costs a parse of the whole page (#2694).
     */
    public static RestResponse withoutEchoedCredentials(RestResponse received, RestRequest signed, BooleanSupplier ingestible) {
        Received sent = received.received().answering(signed);
        Map<String, List<String>> headers = new HashMap<>(received.headers());
        headers.replaceAll((header, values) -> !"Link".equalsIgnoreCase(header) ? values
            : values.stream().map(links -> withoutQueryPairs(links, signed, REDACTED_ADDRESS)).toList());
        String body = received.body();
        if (body == null || body.isEmpty()) return new RestResponse(received.status(), headers, body, received.json(), sent, received.unreadable());
        String marker = markerFor(body);
        String unschemed = replaced(body, schemed(signed), marker);
        String out = withoutQueryPairs(unschemed, signed, marker);
        // the bare values first: they are recognised escaped, and a pair would cut the longer one it begins like
        String bared = replaced(unschemed, bare(signed), marker);
        if (!bared.equals(unschemed)) {
            String withoutBare = withoutQueryPairs(bared, signed, marker);
            if (!withoutBare.equals(out) && !ingestible.getAsBoolean()) out = withoutBare;
        }
        return new RestResponse(received.status(), headers, out, out.equals(body) ? received.json() : RestResponse.asJson(out), sent,
            received.unreadable());
    }

    /** Without the bare values either: for a body no row is read from. */
    static String withoutValues(String body, RestRequest signed) {
        String marker = markerFor(body);
        return withoutQueryPairs(replaced(replaced(body, schemed(signed), marker), bare(signed), marker), signed, marker);
    }

    /**
     * Where a parameter's whole name begins, in a row as in a link: anywhere but after a character a name may hold, where it is
     * the end of another's ({@code sort_key}, {@code $key}, {@code sort%5Fkey}). A letter or a digit that ends the escape of a
     * separator, in JSON or in a URL, is not one.
     */
    static final String NAME_STARTS = nameStarts();

    private static String nameStarts() {
        String separator = "(?i:0[9ad]|2[0236-8bcf]|3[a-f]|5b|7[bc])";   // white space, "#&'(+,/ :;<=>? [ { |
        return "(?:(?<![\\p{L}\\p{N}_.~$@-])|(?<=%" + separator + "|\\\\u00" + separator + "|\\\\[nrtbf]))";
    }

    /**
     * What may not follow {@code value} where it is whole. A short one may begin another ({@code demo-name}); from {@link
     * #MIN_LENGTH} characters on that is no coincidence, and only a letter or a digit goes on with it: in doubt, it is the
     * credential.
     */
    private static String valueEnds(String value) {
        return value.length() < MIN_LENGTH ? "(?![A-Za-z0-9_.~-])" : "(?![A-Za-z0-9])";
    }

    /**
     * Whether {@code text} holds what signs the request, in a form that is a credential wherever it stands: its parameter,
     * under its whole name, or a header's whole {@code Bearer …}. Never a bare value: a tenant's name sent as a header may
     * be in every path.
     */
    static boolean signatureIn(String text, RestRequest signed) {
        return signed.headers().entrySet().stream().anyMatch(h -> signs(h.getKey(), signed) && h.getValue().indexOf(' ') > 0
                && holds(text, "", h.getValue()))
            || signed.credentialParams().stream().anyMatch(name -> Text.present(signed.queryParams().get(name))
                && holds(text, NAME_STARTS + "(?i:" + anyWriting(name) + Echo.EQUALS + ")", signed.queryParams().get(name)));
    }

    /** A header the manifest wrote in clear under such a name ({@code X-Auth-Scope: read items}) signs nothing. */
    private static boolean signs(String header, RestRequest signed) {
        return header.equalsIgnoreCase("Authorization")
            || signed.credentialHeaders().contains(header) && SECRET.matcher(header).matches();
    }

    /** Whether {@code text} holds {@code value} after {@code before}, however written, and whole. */
    private static boolean holds(String text, String before, String value) {
        return Pattern.compile(before + anyWriting(value) + valueEnds(value)).matcher(text).find();
    }

    private static String markerFor(String body) {
        return isMarkup(body) ? REDACTED_MARKUP : REDACTED;
    }

    /**
     * A credential as a source may write it back: {@code name}, kept, then {@code value}, replaced. {@code name} is empty for
     * a bare value; a bare one written in under {@link #MIN_LENGTH} characters is replaced only where it stands alone.
     */
    record Echo(String name, String value) {

        /** What a short value may follow: nothing, no letter or digit, or a whole escape, whose last character may be one. */
        private static final Pattern STARTS_ALONE =
            Pattern.compile("(?:^|[^A-Za-z0-9]|\\\\u[0-9A-Fa-f]{4}|\\\\[nrtbf]|%[0-9A-Fa-f]{2})\\z");
        private static final int LONGEST_ESCAPE = 6;

        /** {@code name}, then {@code value}: two texts in a row. */
        String replacedIn(String body, String marker) {
            // letters and digits are looked for as they are (anyWriting): most bodies hold none of the value's
            if (!body.contains(longestWord(value))) return body;
            return Pattern.compile("(" + anyWriting(name) + ")" + anyWriting(value)).matcher(body).replaceAll(m ->
                Matcher.quoteReplacement(name.isEmpty() && m.group().length() < MIN_LENGTH && !standsAlone(body, m)
                    ? m.group() : m.group(1) + marker));
        }

        /**
         * A query's {@code name=value}, both whole, under the name sent. A neighbour whose name only ends as this one keeps its
         * value, the same one included: a row is never rewritten for it (#2818). In another case the name may be another
         * parameter's too ({@code Key}): it is replaced as an address holds it (#2814), a whole parameter after a {@code ?}, a
         * {@code &} or a {@code ;}.
         */
        String pairReplacedIn(String body, String marker) {
            if (name.isEmpty() || !body.contains(longestWord(value))) return body;
            String written = anyWriting(value);
            // the name's first character is looked for before what precedes it: a page may repeat the pair in every row
            String first = "(?=" + anyWriting(name.substring(0, name.offsetByCodePoints(0, 1))) + ")";
            return Pattern.compile("(" + first + NAME_STARTS + anyWriting(name) + EQUALS + ")" + written + valueEnds(value)
                    + "|(" + PARAM_STARTS + "(?i:" + anyWriting(name) + EQUALS + "))" + written + VALUE_ENDS)
                .matcher(body).replaceAll(m -> Matcher.quoteReplacement((m.group(1) == null ? m.group(2) : m.group(1)) + marker));
        }

        /** What a parameter follows, as it is or escaped in JSON; an entity ends with a {@code ;} already. */
        private static final String PARAM_STARTS = "(?:[?&;]|\\\\u00(?i:26|3f|3b))";
        /** Not a character that goes on with the value: a dot, a comma or a colon does, unless it ends the sentence. */
        private static final String VALUE_ENDS = "(?![A-Za-z0-9_~%+/=@$*-]|\\\\/|[.,:][A-Za-z0-9])";

        /** As it is, escaped in JSON, or an entity. Not URL-encoded: it is then another value's text. */
        private static final String EQUALS = "(?:=|(?i:\\\\u003d|&#0*61;|&#x0*3d;))";

        private static boolean standsAlone(String body, MatchResult m) {
            boolean ends = m.end() == body.length() || !isAsciiLetterOrDigit(body.charAt(m.end()));
            return ends && STARTS_ALONE.matcher(body.substring(Math.max(0, m.start() - LONGEST_ESCAPE), m.start())).find();
        }

        /** The longest run of letters and digits; empty when there is none, which every body contains. */
        private static String longestWord(String value) {
            return Arrays.stream(value.split("[^A-Za-z0-9]+")).max(Comparator.comparingInt(String::length)).orElse("");
        }
    }

    /**
     * {@code text} however a source writes it (#2796), each character on its own, so a mix of writings is one too: as it is,
     * escaped as JSON does ({@code \\/}, {@code \\"}, {@code \\u003d}), as an entity, by number or by one of XML's five names,
     * or URL-encoded. An ASCII letter or digit is looked for as it is only: JSON, XML and URL encoders leave it so. One
     * written as an escape all the same ({@code \\u006b}, {@code &#107;}, {@code %6B}) is not recognised, a documented limit.
     */
    static String anyWriting(String text) {
        StringBuilder out = new StringBuilder();
        text.codePoints().forEach(c -> {
            String as = Character.toString(c);
            if (isAsciiLetterOrDigit(c)) {
                out.append(as);
                return;
            }
            out.append("(?:");   // the character alone comes last: as the end of a value, it would leave its escape's tail
            if (c == '/' || c == '"' || c == '\\') out.append("\\\\").append(Pattern.quote(as)).append('|');
            out.append("(?i:");
            for (char unit : as.toCharArray()) out.append("\\\\u").append("%04x".formatted((int) unit));
            out.append("|&#0*").append(c).append(";|&#x0*").append(Integer.toHexString(c)).append(";|");
            for (byte b : as.getBytes(StandardCharsets.UTF_8)) out.append("%%%02x".formatted(b));
            out.append(')');
            String entity = ENTITIES.get(as);
            if (entity != null) out.append('|').append(entity);
            if (c == ' ') out.append("|\\+");
            out.append('|').append(Pattern.quote(as)).append(')');
        });
        return out.toString();
    }

    private static final Map<String, String> ENTITIES =
        Map.of("&", "&amp;", "<", "&lt;", ">", "&gt;", "\"", "&quot;", "'", "&apos;");

    private static boolean isAsciiLetterOrDigit(int c) {
        return c < 128 && Character.isLetterOrDigit(c);
    }

    /**
     * {@code Bearer …}, which no row writes, whatever its length. Of the headers whose name says they carry a credential only:
     * another the manifest declares may hold any text ({@code X-Tenant: ACME France}), which a row may write (#2814).
     */
    private static Set<Echo> schemed(RestRequest signed) {
        Set<Echo> found = new LinkedHashSet<>();
        signed.headers().forEach((name, value) -> {
            if (!isCredential(name, value, Set.of())) return;
            int space = value.indexOf(' ');
            if (space > 0 && SCHEME.matcher(value.substring(0, space)).matches() && Text.present(value.substring(space + 1))) {
                found.add(new Echo(value.substring(0, space + 1), value.substring(space + 1)));
            }
        });
        return found;
    }

    private static String replaced(String body, Set<Echo> echoes, String marker) {
        String out = body;
        for (Echo echo : longestFirst(echoes)) out = echo.replacedIn(out, marker);
        return out;
    }

    /**
     * Without the values of a query's {@code name=value}, escaped or not, the link to the next page included (#2810): the
     * pagination reads it as the source wrote it ({@link Received}). A pair inside another parameter's value
     * ({@code next=page%3D2%26apikey%3D…}) stays: hidden there, that parameter could not be sent back.
     */
    private static String withoutQueryPairs(String text, RestRequest signed, String marker) {
        return withoutPairs(text, queryPairs(signed), marker);
    }

    private static String withoutPairs(String text, Set<Echo> pairs, String marker) {
        String out = text;
        for (Echo pair : longestFirst(pairs)) out = pair.pairReplacedIn(out, marker);
        return out;
    }

    private static Set<Echo> queryPairs(RestRequest signed) {
        Set<Echo> found = new LinkedHashSet<>();
        signed.queryParams().forEach((name, value) -> {
            if (isCredential(name, value, signed.credentialParams())) found.add(new Echo(name, value));
        });
        return found;
    }

    /** The bare values: as sent, a Basic pair decoded, each value of a session cookie. */
    static Set<Echo> bare(RestRequest signed) {
        Set<Echo> found = new LinkedHashSet<>();
        signed.headers().forEach((name, value) -> {
            if (!isCredential(name, value, signed.credentialHeaders())) return;
            int space = value.indexOf(' ');
            boolean schemed = space > 0 && SCHEME.matcher(value.substring(0, space)).matches();
            String credential = schemed ? value.substring(space + 1).strip() : value;
            add(credential, found);
            add(value, found);   // whole too: only an Authorization is known to begin with a scheme ({@code ACME France})
            // A session cookie (#1751): a source that echoes it writes its value alone, not the header.
            if (name.equalsIgnoreCase("Cookie")) {
                for (String pair : value.split(";")) {
                    int eq = pair.indexOf('=');
                    if (eq > 0) add(pair.substring(eq + 1).strip(), found);
                }
            }
            if (schemed && value.substring(0, space).equalsIgnoreCase("basic")) {
                try {
                    String pair = new String(Base64.getDecoder().decode(credential), StandardCharsets.UTF_8);
                    add(pair, found);
                    add(pair.substring(pair.indexOf(':') + 1), found);
                } catch (IllegalArgumentException notBase64) {
                    // a Basic value that is not base64 is only the value itself
                }
            }
        });
        signed.queryParams().forEach((name, value) -> {
            if (isCredential(name, value, signed.credentialParams())) add(value, found);
        });
        return found;
    }

    private static void add(String credential, Set<Echo> found) {
        if (!credential.isBlank()) found.add(new Echo("", credential));
    }

    /**
     * Whether the body is markup (XML, a SOAP envelope, an HTML page): its first character past whitespace and a BOM
     * is {@code <}. Read by index — the body is a whole page, on every response.
     */
    private static boolean isMarkup(String body) {
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c != '\uFEFF' && !Character.isWhitespace(c)) return c == '<';
        }
        return false;
    }

    private static boolean isCredential(String name, String value, Set<String> declared) {
        return Text.present(value) && (declared.contains(name) || SECRET.matcher(name).matches());
    }

    /** Longest first, so no shorter value cuts into a longer one. */
    private static List<Echo> longestFirst(Set<Echo> echoes) {
        return echoes.stream()
            .sorted(Comparator.comparingInt((Echo e) -> e.name().length() + e.value().length()).reversed()).toList();
    }
}

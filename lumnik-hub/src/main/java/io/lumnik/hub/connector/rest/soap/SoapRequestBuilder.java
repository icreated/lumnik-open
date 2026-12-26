package io.lumnik.hub.connector.rest.soap;

import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.Urls;

import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds a SOAP 1.1 request: wraps the (placeholder-substituted) body template in a
 * {@code <soap:Envelope>}, posts to {@code base_url + path} with {@code Content-Type: text/xml} and a
 * {@code SOAPAction} header. The optional header template becomes {@code <soap:Header>} content.
 * Mirrors {@code GraphQlRequestBuilder} (a request-shape on the HTTP engine).
 *
 * <p>Placeholders ({@code {{...}}}): {@code page_size} / {@code cursor} are the pagination values,
 * {@code page} the 1-based page number a custom service pages by;
 * {@code secret:NAME} and {@code env:NAME} resolve through {@code secrets} (the hub passes the tenant's lm secret
 * registry). An
 * unresolved placeholder fails fast (never sent literally; never logged).
 */
public final class SoapRequestBuilder {

    private static final String SOAP_NS = "http://schemas.xmlsoap.org/soap/envelope/";
    // Hyphens are accepted in names (e.g. MY-TOKEN, AWS-SECRET-KEY) — included so the
    // fail-fast "unresolved placeholder" guard applies instead of sending the literal on the wire.
    private static final Pattern TOKEN    = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_:\\-]+)\\s*}}");
    // Broad sentinel: catches any {{...}} that TOKEN didn't match (e.g. a dot in the name).
    private static final Pattern LEFTOVER = Pattern.compile("\\{\\{[^}]*}}");

    /** Help text naming every placeholder {@link Token} knows — the validator's hint and description. */
    public static final String PLACEHOLDERS =
        "{{page_size}}, {{cursor}} (row offset from 0), {{page}} (page number from 1), {{secret:NAME}}, {{env:NAME}}";

    /**
     * The placeholder shapes: one classification for rendering and for the validator (#1387). {@code {{env:NAME}}}
     * is a {@code {{secret:NAME}}} under its older name: it read the hub's environment until #2000.
     */
    private enum Token {
        PAGE_SIZE, CURSOR, PAGE, SECRET;

        static Optional<Token> of(String token) {
            if (token.startsWith("secret:") || token.startsWith("env:")) return Optional.of(SECRET);
            return switch (token) {
                case "page_size" -> Optional.of(PAGE_SIZE);
                case "cursor"    -> Optional.of(CURSOR);
                case "page"      -> Optional.of(PAGE);
                default          -> Optional.empty();
            };
        }
    }

    private SoapRequestBuilder() {}

    /** Every placeholder of TEMPLATE that rendering would refuse as unknown, as written — so apply
     *  refuses what a run would. */
    public static List<String> unknownPlaceholders(String template) {
        if (template == null) return List.of();
        return LEFTOVER.matcher(template).results().map(MatchResult::group)
            .filter(p -> {
                Matcher m = TOKEN.matcher(p);
                return !m.matches() || Token.of(m.group(1)).isEmpty();
            })
            .toList();
    }

    public static RestRequest render(String baseUrl, String path, String soapAction,
                                     String headerTemplate, String bodyTemplate,
                                     String pageSize, String cursor, String page,
                                     UnaryOperator<String> secrets) {
        if (bodyTemplate == null) {
            throw new ConfigValidationException("SOAP body template must not be null — the validator requires 'body'");
        }
        String body = subst(bodyTemplate, pageSize, cursor, page, secrets);
        StringBuilder env = new StringBuilder()
            .append("<soap:Envelope xmlns:soap=\"").append(SOAP_NS).append("\">");
        if (Text.present(headerTemplate)) {
            env.append("<soap:Header>").append(subst(headerTemplate, pageSize, cursor, page, secrets)).append("</soap:Header>");
        }
        env.append("<soap:Body>").append(body).append("</soap:Body></soap:Envelope>");

        String url = Urls.join(baseUrl, path == null ? "" : path);
        return RestRequest.post(url, env.toString())
            .withHeader("Content-Type", "text/xml; charset=utf-8")
            // SOAP 1.1 requires the SOAPAction header (an empty quoted string is valid).
            .withHeader("SOAPAction", "\"" + (soapAction == null ? "" : soapAction) + "\"");
    }

    /**
     * Substitute {@code {{...}}} tokens; fail fast on an unknown/unresolved one.
     *
     * <p>Resolving a token is its own concern ({@link #resolveToken}); this method is the scan and
     * the never-echo guard that refuses anything which survived it.
     */
    private static String subst(String template, String pageSize, String cursor, String page,
                                UnaryOperator<String> secrets) {
        Matcher m = TOKEN.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String value = resolveToken(m.group(1), pageSize, cursor, page, secrets);
            m.appendReplacement(out, Matcher.quoteReplacement(escapeXml(value)));
        }
        m.appendTail(out);
        String result = out.toString();
        // Post-substitution guard: any {{...}} that TOKEN didn't match (e.g. a dot in the name) would
        // survive here and be sent on the wire — fail fast to honour the never-echo contract.
        Matcher leftover = LEFTOVER.matcher(result);
        if (leftover.find()) {
            // the template's own text names it; one a substituted value brought (a secret's) is never quoted (#2683)
            String named = template.contains(leftover.group()) ? ": " + leftover.group() : "";
            throw new ConfigValidationException("unresolved placeholder in SOAP template" + named);
        }
        return result;
    }

    /**
     * Each token shape, failing fast rather than sending something wrong on the wire: an absent
     * pagination value would otherwise NPE inside quoteReplacement, and an unresolved secret would go
     * out as the literal {@code {{secret:NAME}}}.
     */
    private static String resolveToken(String token, String pageSize, String cursor, String page,
                                       UnaryOperator<String> secrets) {
        Token kind = Token.of(token).orElseThrow(() -> new ConfigValidationException("unknown placeholder: " + token));
        return switch (kind) {
            case PAGE_SIZE -> required(pageSize, token);
            case CURSOR    -> required(cursor, token);
            case PAGE      -> required(page, token);
            case SECRET    -> resolved(secrets, token);
        };
    }

    private static String resolved(UnaryOperator<String> resolver, String token) {
        String name = token.substring(token.indexOf(':') + 1);
        // Guard the resolver itself: a null resolver must fail closed, not NPE.
        String value = resolver == null ? null : resolver.apply(name);
        if (value == null) {
            // Fail closed: do not send "{{secret:NAME}}" literally, and do not echo any value.
            throw new ConfigValidationException("unresolved secret/env placeholder: " + name);
        }
        return value;
    }

    private static String required(String value, String token) {
        if (value == null) {
            throw new ConfigValidationException("missing pagination value for placeholder: " + token);
        }
        return value;
    }

    /** Escapes XML text-content special characters to prevent malformed XML and injection. */
    private static String escapeXml(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}

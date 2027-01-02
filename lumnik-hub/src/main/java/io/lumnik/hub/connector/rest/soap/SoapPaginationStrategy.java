package io.lumnik.hub.connector.rest.soap;

import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.RestResponse;
import io.lumnik.hub.connector.rest.pagination.EndpointConfig;
import io.lumnik.hub.connector.rest.pagination.PagesRead;
import io.lumnik.hub.connector.rest.pagination.PaginationStrategy;
import io.lumnik.hub.connector.rest.pagination.PaginationSupport;


import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Offset-style SOAP pagination — the real Siebel QueryPage shape. {@code StartRowNum} (the
 * {@code {{cursor}}} placeholder) starts at 0 and advances by {@code page_size} each page. It stops
 * when (first match wins): {@code last_page_path} is {@code true}; else {@code has_more_path} is
 * {@code false}; else the last page returned fewer than {@code page_size} items.
 *
 * <p>The request is built by {@link SoapRequestBuilder} (POST + envelope). The render context
 * (templates, action, base_url, path) is captured in {@link #first} — a fresh strategy is built per
 * chunk, so no cross-run state leaks. Reads {@code resp.json()}, which the reader has already
 * converted from XML via {@link XmlBodyParser}.
 */
public class SoapPaginationStrategy implements PaginationStrategy {

    private final UnaryOperator<String> secrets;
    private final int pageSize;
    private final String lastPagePath;   // optional: TRUE => stop
    private final String hasMorePath;    // optional: FALSE => stop
    private final String responsePath;

    // Render context captured in first().
    private String baseUrl, path, soapAction, headerTemplate, bodyTemplate;
    private long offset;

    /** No secret behind it: a {@code {{secret:}}} or {@code {{env:}}} placeholder is refused (unit tests). */
    public SoapPaginationStrategy(Map<String, String> c) { this(c, name -> null); }

    /** @param secrets what {@code {{secret:NAME}}} and {@code {{env:NAME}}} resolve through: the tenant's registry. */
    public SoapPaginationStrategy(Map<String, String> c, UnaryOperator<String> secrets) {
        this.secrets = secrets;
        this.pageSize = parsePositive(c.get("page_size"));
        this.lastPagePath = PaginationSupport.optional(c.get("last_page_path"));
        this.hasMorePath = PaginationSupport.optional(c.get("has_more_path"));
        this.responsePath = c.get("response_path");
    }

    @Override
    public RestRequest first(EndpointConfig cfg, Object incremental) {
        Map<String, Object> raw = cfg.raw();
        this.baseUrl = cfg.baseUrl();
        this.path = cfg.path();
        this.soapAction = str(raw.get("soap_action"));
        this.headerTemplate = str(raw.get("header"));
        this.bodyTemplate = str(raw.get("body"));
        this.offset = 0L;
        return render(offset);
    }

    @Override
    public RestRequest next(RestResponse resp, RestRequest current) {
        if (!hasMore(resp)) return null;
        offset += pageSize;
        RestRequest next = render(offset);
        if (current == null) return next;
        // Carry forward connector-level headers and query params from the current page.
        // SOAP-specific headers set by render() (Content-Type, SOAPAction) override the base.
        // Auth headers in current are re-applied/overwritten by the reader — no double-auth risk.
        // Built from current, so what the manifest declares as a credential stays declared (#2814).
        RestRequest page = current.withUrl(next.url()).withBody(next.body());
        for (Map.Entry<String, String> h : next.headers().entrySet()) page = page.withHeader(h.getKey(), h.getValue());
        return page;
    }

    @Override
    public boolean announcesNext(RestResponse resp, PagesRead before) {
        return lastPagePath != null || hasMorePath != null;
    }

    @Override
    public List<Map<String, Object>> items(RestResponse resp) {
        return PaginationSupport.items(resp.json(), responsePath);
    }

    private RestRequest render(long cursor) {
        return SoapRequestBuilder.render(baseUrl, path, soapAction, headerTemplate, bodyTemplate,
            String.valueOf(pageSize), String.valueOf(cursor), String.valueOf(cursor / pageSize + 1), secrets);
    }

    /** The pre-flight refuses a flag the run would: read here, with nothing to add to the page. */
    @Override
    public String firstPageNote(RestResponse resp) {
        hasMore(resp);
        return "";
    }

    /** Stop signals, in priority order. A flag that is missing stops the read: it never loops for ever. */
    private boolean hasMore(RestResponse resp) {
        if (lastPagePath != null) {
            return Boolean.FALSE.equals(PaginationSupport.xmlFlag(resp.json(), lastPagePath, "last_page_path"));
        }
        if (hasMorePath != null) {
            return Boolean.TRUE.equals(PaginationSupport.xmlFlag(resp.json(), hasMorePath, "has_more_path"));
        }
        return items(resp).size() >= pageSize;            // no flag → stop on a short page
    }

    private static String str(Object o) { return o == null ? null : String.valueOf(o); }

    private static int parsePositive(String s) {
        if (Text.blank(s))
            throw new ConfigValidationException("SOAP page_size is required and must be a positive integer");
        try {
            int n = Integer.parseInt(s.trim());
            if (n <= 0) throw new ConfigValidationException("SOAP page_size must be positive, got: " + n);
            return n;
        } catch (NumberFormatException e) {
            throw new ConfigValidationException("SOAP page_size must be a positive integer, got: " + s);   // the operator's value, said once
        }
    }
}

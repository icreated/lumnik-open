package io.lumnik.hub.connector.rest.pagination;

import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.RestResponse;

import java.util.List;
import java.util.Map;

/**
 * Follows a {@code next} URL found in the response BODY until it is null/absent. Covers the modern
 * Node/Python conventions that put the full next URL in the payload (Django REST {@code $.next},
 * JSON:API / NestJS {@code $.links.next}, Spring HATEOAS {@code $._links.next.href}) — the client
 * follows URLs and is agnostic to whether the server paginates by page or cursor.
 */
public class BodyLinkPaginationStrategy implements PaginationStrategy {

    private final String linkPath;
    private final String responsePath;

    public BodyLinkPaginationStrategy(Map<String, String> c) {
        this.linkPath     = c.get("link_path");
        this.responsePath = c.get("response_path");
        // Fail fast on a misconfigured strategy (the validator also requires these): without them
        // next() would silently never advance and items() would always be empty — partial ingestion.
        if (Text.blank(linkPath)) {
            throw new ConfigValidationException("body-link pagination requires 'link_path'");
        }
        if (Text.blank(responsePath)) {
            throw new ConfigValidationException("body-link pagination requires 'response_path'");
        }
    }

    @Override
    public RestRequest first(EndpointConfig cfg, Object incremental) {
        return PaginationSupport.baseRequest(cfg);
    }

    @Override
    public RestRequest next(RestResponse resp, RestRequest current) {
        String url = PaginationSupport.nextLink(resp, linkPath);
        return url == null ? null : PaginationSupport.follow(url, resp, current);
    }

    @Override
    public List<Map<String, Object>> items(RestResponse resp) {
        return PaginationSupport.items(resp.json(), responsePath);
    }
}

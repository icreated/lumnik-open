package io.lumnik.hub.connector.rest;

import java.util.*;

/**
 * @param credentialHeaders the headers whose value the manifest declares as a credential: the auth block's, or one resolved
 *                          from {@code lm secret}. What a source repeats of them is hidden, whatever their name (#2814)
 * @param credentialParams  the query parameters the auth block added, likewise
 */
public record RestRequest(
    String method,
    String url,
    Map<String,String> headers,
    Map<String,String> queryParams,
    String body,
    Set<String> credentialHeaders,
    Set<String> credentialParams
) {
    public RestRequest {
        Objects.requireNonNull(method); Objects.requireNonNull(url);
        headers     = headers     == null ? Map.of() : Map.copyOf(headers);
        queryParams = queryParams == null ? Map.of() : Map.copyOf(queryParams);
        credentialHeaders = Set.copyOf(credentialHeaders);
        credentialParams  = Set.copyOf(credentialParams);
    }

    public RestRequest(String method, String url, Map<String,String> headers, Map<String,String> queryParams, String body) {
        this(method, url, headers, queryParams, body, Set.of(), Set.of());
    }

    public static RestRequest get(String url) { return new RestRequest("GET", url, Map.of(), Map.of(), null); }
    public static RestRequest post(String url, String body) { return new RestRequest("POST", url, Map.of(), Map.of(), body); }

    public RestRequest withHeader(String name, String value) {
        return new RestRequest(method, url, plus(headers, name, value), queryParams, body, credentialHeaders, credentialParams);
    }
    public RestRequest withQuery(String name, String value) {
        return new RestRequest(method, url, headers, plus(queryParams, name, value), body, credentialHeaders, credentialParams);
    }
    /** As {@link #withHeader}, its value a credential. */
    public RestRequest withCredentialHeader(String name, String value) {
        return new RestRequest(method, url, plus(headers, name, value), queryParams, body, plus(credentialHeaders, name), credentialParams);
    }
    /** As {@link #withQuery}, its value a credential. */
    public RestRequest withCredentialQuery(String name, String value) {
        return new RestRequest(method, url, headers, plus(queryParams, name, value), body, credentialHeaders, plus(credentialParams, name));
    }
    public RestRequest withBody(String b) { return new RestRequest(method, url, headers, queryParams, b, credentialHeaders, credentialParams); }
    public RestRequest withUrl(String u)  { return new RestRequest(method, u, headers, queryParams, body, credentialHeaders, credentialParams); }

    private static Map<String,String> plus(Map<String,String> held, String name, String value) {
        Map<String,String> all = new HashMap<>(held); all.put(name, value);
        return all;
    }

    private static Set<String> plus(Set<String> held, String name) {
        Set<String> all = new HashSet<>(held); all.add(name);
        return all;
    }

    /**
     * The request to a next URL the server wrote (a {@code Link} header, a body link): the server's URL is
     * authoritative, so a query param it already carries is not added again — Gitea and GitHub echo every param
     * into their next link, and appending ours too grew the URL by one copy per page (#1633). A param the URL
     * does not carry still rides, as with {@link #withUrl}.
     */
    public RestRequest following(String u) {
        Set<String> carried = queryKeys(u);
        Map<String,String> q = new HashMap<>(queryParams);
        q.keySet().removeIf(carried::contains);
        return new RestRequest(method, u, headers, q, body, credentialHeaders, credentialParams);
    }

    /** The names of the query parameters a URL already carries, decoded. */
    public static Set<String> queryKeys(String url) {
        int at = url.indexOf('?');
        if (at < 0) return Set.of();
        int hash = url.indexOf('#', at);
        String query = url.substring(at + 1, hash < 0 ? url.length() : hash);
        Set<String> keys = new HashSet<>();
        for (String pair : query.split("&")) {
            if (!pair.isEmpty()) keys.add(Urls.paramName(pair));
        }
        return keys;
    }
}

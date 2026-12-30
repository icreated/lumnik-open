package io.lumnik.hub.connector.rest.pagination;

import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.RestResponse;

import java.util.List;
import java.util.Map;

public class PagePaginationStrategy implements PaginationStrategy {

    private final String pageParam;
    private final String sizeParam;
    /** As many empty pages in a row end a read, whatever the page count says. */
    private static final int HOLES = 3;

    private final String responsePath;
    private final int size;
    private final int startPage;
    private final String totalPagesPath;
    private final String totalPath;
    private final String hasMorePath;
    private final String lastPath;
    private final boolean emptyCheck;
    private final boolean inBody;

    public PagePaginationStrategy(Map<String, String> c) {
        this.pageParam      = c.get("page_param");
        if (Text.blank(pageParam)) {
            throw new ConfigValidationException("page pagination requires 'page_param'");
        }
        // size_param is optional; a blank one is absent, so first() never emits an empty-name param.
        this.sizeParam      = PaginationSupport.optional(c.get("size_param"));
        this.size           = Integer.parseInt(c.getOrDefault("size", "50"));
        this.startPage      = Integer.parseInt(c.getOrDefault("start_page", "1"));
        this.totalPagesPath = PaginationSupport.optional(c.get("total_pages_path"));
        this.totalPath      = PaginationSupport.optional(c.get("total_path"));
        this.hasMorePath    = PaginationSupport.optional(c.get("has_more_path"));
        this.lastPath       = PaginationSupport.optional(c.get("last_path"));
        this.emptyCheck     = Boolean.parseBoolean(c.getOrDefault("empty_check", "true"));
        this.responsePath   = c.get("response_path");
        this.inBody         = PaginationSupport.bindsInBody(c);
        if (inBody && pageParam.equals(sizeParam)) {
            throw new ConfigValidationException("param_binding body writes page and size as two keys: page_param and size_param differ");
        }
    }

    private int readParam(RestRequest r, String name, int fallback) {
        return inBody ? PaginationSupport.bodyNumber(r, name, fallback)
            : Integer.parseInt(r.queryParams().getOrDefault(name, String.valueOf(fallback)));
    }

    private RestRequest withParam(RestRequest r, String name, int value) {
        return inBody ? PaginationSupport.withBodyNumbers(r, Map.of(name, (long) value)) : r.withQuery(name, String.valueOf(value));
    }

    @Override
    public RestRequest first(EndpointConfig cfg, Object incremental) {
        RestRequest r = PaginationSupport.baseRequest(cfg);
        r = withParam(r, pageParam, startPage);   // page_param is required (checked in ctor)
        // size_param is optional (some APIs have a fixed page size); skip it when absent —
        // withQuery(null, …) would NPE in RestRequest's Map.copyOf (null keys rejected).
        if (sizeParam != null) r = withParam(r, sizeParam, size);
        return r;
    }

    @Override
    public RestRequest next(RestResponse resp, RestRequest current) {
        return next(resp, current, new PagesRead((long) (readParam(current, pageParam, startPage) - startPage) * size, false, 0, false));
    }

    @Override
    public RestRequest next(RestResponse resp, RestRequest current, PagesRead before) {
        int currentPage = readParam(current, pageParam, startPage);
        boolean pagesLeft = false;
        if (totalPagesPath != null) {
            Long tp = PaginationSupport.number(resp.json(), totalPagesPath, "total_pages_path");
            // Stop once every page is fetched. pages-fetched = currentPage - startPage + 1, which is
            // correct for both 0-indexed (start_page=0) and 1-indexed APIs — no over-fetch past the last.
            if (tp != null && currentPage - startPage + 1 >= tp.intValue()) return null;
            pagesLeft = tp != null && !before.filtered();
        }
        var page = items(resp);   // read once: the total check and the empty check both count it
        // Only when size_param is sent. By the rows read, not the size asked: a source that caps it answers fewer (#2834).
        if (sizeParam != null) {
            var total = PaginationSupport.declaredItems(resp.json(), totalPath);
            if (total.isPresent() && before.rows() + page.size() >= total.getAsLong()) return null;
        }
        if (hasMorePath != null) {
            Boolean hm = PaginationSupport.flag(resp.json(), hasMorePath, "has_more_path");
            if (!Boolean.TRUE.equals(hm)) return null;
        }
        if (lastPath != null) {
            Boolean last = PaginationSupport.flag(resp.json(), lastPath, "last_path");
            if (Boolean.TRUE.equals(last)) return null;
        }
        // An empty page ends the read, unless the source counts pages after it (#2834): then it is a hole. A count that is
        // too high would be followed page by page: a few holes in a row are the end.
        if (emptyCheck && page.isEmpty() && (!pagesLeft || before.emptyInARow() + 1 >= HOLES)) return null;
        return withParam(current, pageParam, currentPage + 1);
    }

    /** A flag does, and so does a count, but the whole list's says nothing of a filtered one. */
    @Override
    public boolean announcesNext(RestResponse resp, PagesRead before) {
        return hasMorePath != null
            || lastPath != null && PaginationSupport.flag(resp.json(), lastPath, "last_path") != null
            || !before.filtered() && (totalPagesPath != null && PaginationSupport.number(resp.json(), totalPagesPath, "total_pages_path") != null
                || sizeParam != null && PaginationSupport.declaredItems(resp.json(), totalPath).isPresent());
    }

    @Override
    public String firstPageNote(RestResponse resp) {
        return sizeParam == null ? "" : PaginationSupport.shortPage(items(resp).size(), size, "size");
    }

    @Override
    public List<Map<String, Object>> items(RestResponse resp) {
        return PaginationSupport.items(resp.json(), responsePath);
    }
}

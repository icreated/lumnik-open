package io.lumnik.hub.connector.rest.pagination;

import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.rest.RestRequest;
import io.lumnik.hub.connector.rest.RestResponse;

import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

public class OffsetPaginationStrategy implements PaginationStrategy {

    private final String offsetParam, limitParam, responsePath, totalPath;
    private final int limit;
    private final boolean inBody;

    public OffsetPaginationStrategy(Map<String, String> c) {
        this.offsetParam  = c.get("offset_param");
        this.limitParam   = c.get("limit_param");
        this.limit        = Integer.parseInt(c.getOrDefault("limit", "100"));
        this.totalPath    = c.get("total_path");
        this.responsePath = c.get("response_path");
        this.inBody       = PaginationSupport.bindsInBody(c);
        if (Text.blank(offsetParam) || Text.blank(limitParam)) {
            throw new ConfigValidationException("offset pagination requires 'offset_param' and 'limit_param'");
        }
        if (inBody && oneParameter()) {
            throw new ConfigValidationException("param_binding body needs two parameters: offset_param and limit_param differ");
        }
    }

    @Override
    public RestRequest first(EndpointConfig cfg, Object incremental) {
        return at(PaginationSupport.baseRequest(cfg), 0);
    }

    @Override
    public RestRequest next(RestResponse resp, RestRequest current) {
        return next(resp, current, PagesRead.none(false));
    }

    @Override
    public RestRequest next(RestResponse resp, RestRequest current, PagesRead before) {
        int n = items(resp).size();
        if (n == 0) return null;
        int read = offsetOf(current) + n;
        // From the rows answered, not the limit asked (#2834): a source that caps the limit answers a short page. So does one
        // that leaves a row out of the page it has cut: its next page then holds a row again, never misses one, and the rows
        // counted reach the total before the end. After a short page, only an empty one says that there is nothing left.
        return before.shortPage() || !reached(resp, read) ? at(current, read) : null;
    }

    @Override
    public boolean announcesNext(RestResponse resp, PagesRead before) {
        OptionalLong declared = PaginationSupport.declaredItems(resp.json(), totalPath);
        return !before.filtered() && declared.isPresent() && before.rows() + items(resp).size() < declared.getAsLong();
    }

    @Override
    public RestRequest beyond(RestRequest current, int rows) {
        return at(current, offsetOf(current) + rows);
    }

    private boolean reached(RestResponse resp, long read) {
        OptionalLong declared = PaginationSupport.declaredItems(resp.json(), totalPath);
        return declared.isPresent() && read >= declared.getAsLong();
    }

    @Override
    public int asked() {
        return limit;
    }

    @Override
    public String firstPageNote(RestResponse resp) {
        String note = PaginationSupport.shortPage(items(resp).size(), limit, "limit");
        return note.isEmpty() ? note : note + " — a run asks on until an empty page";
    }

    /**
     * One parameter named twice carries both, {@code offset,count} — PrestaShop's {@code limit=0,50} (#1754), MySQL's
     * {@code LIMIT o,n}. Named apart, each carries its own.
     */
    private boolean oneParameter() {
        return offsetParam.equals(limitParam);
    }

    private RestRequest at(RestRequest req, int offset) {
        if (inBody) {
            return PaginationSupport.withBodyNumbers(req, Map.of(offsetParam, (long) offset, limitParam, (long) limit));
        }
        return oneParameter() ? req.withQuery(offsetParam, offset + "," + limit)
            : req.withQuery(offsetParam, String.valueOf(offset)).withQuery(limitParam, String.valueOf(limit));
    }

    private int offsetOf(RestRequest req) {
        if (inBody) return PaginationSupport.bodyNumber(req, offsetParam, 0);
        String v = req.queryParams().getOrDefault(offsetParam, "0");
        return Integer.parseInt(oneParameter() ? v.split(",", 2)[0] : v);
    }

    @Override
    public List<Map<String, Object>> items(RestResponse resp) {
        return PaginationSupport.items(resp.json(), responsePath);
    }
}

package io.lumnik.hub.metric;

import io.lumnik.hub.api.ApiErrors;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/** A metric an Entity joins, kept from a delete or a breaking re-apply ({@link MetricJoinedException}): a {@code 409}. */
@Provider
public class MetricJoinedMapper implements ExceptionMapper<MetricJoinedException> {

    @Override
    public Response toResponse(MetricJoinedException ex) {
        return ApiErrors.conflict(ex.getMessage());
    }
}

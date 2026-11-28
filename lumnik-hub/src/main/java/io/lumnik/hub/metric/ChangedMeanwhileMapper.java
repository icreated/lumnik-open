package io.lumnik.hub.metric;

import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.metric.MetricViewCompiler.ChangedMeanwhile;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/**
 * A metric apply or delete that gave up, the row moving under each attempt ({@link ChangedMeanwhile}): a {@code 409}
 * asking the caller to retry, in the hub's dress ({@link ApiErrors#conflict}). Nothing was changed.
 */
@Provider
public class ChangedMeanwhileMapper implements ExceptionMapper<ChangedMeanwhile> {

    @Override
    public Response toResponse(ChangedMeanwhile ex) {
        return ApiErrors.conflict(ex.getMessage());
    }
}

package io.lumnik.hub.unit;

import io.lumnik.hub.api.ApiErrors;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/**
 * A kind: Units apply or delete the store refused ({@link UnitsStore.Refused}, #2539): its status, in the hub's dress
 * ({@link ApiErrors#status}). Nothing was written.
 */
@Provider
public class UnitsRefusedMapper implements ExceptionMapper<UnitsStore.Refused> {
    @Override
    public Response toResponse(UnitsStore.Refused ex) {
        return ApiErrors.status(ex.status(), ex.getMessage()).build();
    }
}

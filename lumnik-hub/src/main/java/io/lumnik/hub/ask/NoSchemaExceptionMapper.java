package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.NoSchemaException;
import io.lumnik.hub.api.ApiErrors;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

/**
 * No schema for the scope, or a stored card that cannot be read ({@link NoSchemaException}, #2669): a {@code 409} with
 * its message, which names the gesture. The chat keeps its own catch: rag runs without the hub.
 */
@Provider
public class NoSchemaExceptionMapper implements ExceptionMapper<NoSchemaException> {

    private static final Logger LOG = Logger.getLogger(NoSchemaExceptionMapper.class);

    @Override
    public Response toResponse(NoSchemaException ex) {
        // the operator's trace of a broken card (every view of its scope answers this until it is replaced), the
        // parser's own text beside it; a scope with no card at all is no fault
        if (ex.getCause() != null) LOG.warnf("a door refused: %s (%s)", ex.getMessage(), ex.getCause());
        return ApiErrors.conflict(ex.getMessage());
    }
}

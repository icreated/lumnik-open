package io.lumnik.hub.connector.transport.s3;

import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.export.AuthoredFailure;

/**
 * The tenant's secret registry holds no S3 key pair under the names the configuration gives. The same type and message
 * as before, an {@link IllegalStateException}; typed (#2234) so an export destination counts it as its configuration
 * refused, and authored, as {@code OutboundRefusedException} is: the message names the {@code _env} keys, never a value.
 * A connector run stores it as written too (#2683).
 */
public class S3CredentialsUnavailableException extends IllegalStateException implements AuthoredFailure, AuthoredRunFailure {

    public S3CredentialsUnavailableException(String message) {
        super(message);
    }
}

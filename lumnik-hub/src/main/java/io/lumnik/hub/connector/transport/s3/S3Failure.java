package io.lumnik.hub.connector.transport.s3;

import io.lumnik.hub.connector.rest.OutboundFailure;
import software.amazon.awssdk.awscore.exception.AwsServiceException;

import java.util.Set;

/**
 * An S3 failure in words, the hub's: its HTTP status and S3 error code — what an operator acts on — never the SDK's
 * message, which carries the request id, the host and the address (#2658, #2683). Anything else from the SDK (a
 * connection that failed) is said by its kind. Shared by a connector run's S3 source and an export's S3 destination.
 *
 * <p>The code is the answer's {@code <Code>}, written by whatever listens at {@code endpoint_url}: an S3-compatible
 * store is the tenant's choice. Only S3's own codes are said ({@link #S3_CODES}); any other is the status alone
 * (review of #2689).
 */
public final class S3Failure {

    private S3Failure() {}

    public static String describe(RuntimeException e) {
        if (e instanceof AwsServiceException ase) {
            String code = ase.awsErrorDetails() == null ? null : ase.awsErrorDetails().errorCode();
            return "HTTP " + ase.statusCode() + (code != null && S3_CODES.contains(code) ? " " + code : "");
        }
        return OutboundFailure.describe(e);
    }

    /** S3's documented error codes, and the throttling ones its clients meet: fixed words an operator can look up. */
    static final Set<String> S3_CODES = Set.of(
        "AccessDenied", "AccountProblem", "AllAccessDisabled", "AuthorizationHeaderMalformed", "BadDigest",
        "BucketAlreadyExists", "BucketAlreadyOwnedByYou", "BucketNotEmpty", "ConditionalRequestConflict",
        "EntityTooLarge", "EntityTooSmall", "ExpiredToken", "IllegalLocationConstraintException", "IncompleteBody",
        "InternalError", "InvalidAccessKeyId", "InvalidArgument", "InvalidBucketName", "InvalidBucketState",
        "InvalidDigest", "InvalidObjectState", "InvalidPart", "InvalidPartOrder", "InvalidRange", "InvalidRequest",
        "InvalidSecurity", "InvalidStorageClass", "InvalidToken", "KeyTooLongError", "MalformedXML", "MethodNotAllowed",
        "MissingContentLength", "MissingSecurityHeader", "NoSuchBucket", "NoSuchKey", "NoSuchUpload", "NoSuchVersion",
        "NotImplemented", "PermanentRedirect", "PreconditionFailed", "RequestLimitExceeded", "RequestTimeTooSkewed",
        "RequestTimeout", "ServiceUnavailable", "SignatureDoesNotMatch", "SlowDown", "TemporaryRedirect", "Throttling",
        "ThrottlingException", "TokenRefreshRequired", "XAmzContentSHA256Mismatch");
}

package io.lumnik.hub.export.destination.s3;

import io.lumnik.hub.connector.transport.s3.S3Failure;
import io.lumnik.hub.export.destination.FileDestination;
import io.lumnik.hub.export.destination.FileDestinationCollisionException;
import io.lumnik.hub.export.destination.FileDestinationException;
import io.lumnik.hub.export.destination.PublishedArtifact;
import io.lumnik.hub.export.destination.SameBytes;
import org.jboss.logging.Logger;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Optional;

/**
 * Streams into a multipart upload (or, for a small artifact, a buffer that was never sent), then
 * publishes it on {@link #commit()} with a conditional {@code PutObject} /
 * {@code CompleteMultipartUpload} carrying {@code If-None-Match: *}. The uncommitted upload is the
 * S3 counterpart of the SFTP {@code .part} file, and the conditional write that of the bare
 * no-clobber rename. See the design doc / issue #679.
 */
public class S3FileDestination implements FileDestination {

    private static final Logger LOG = Logger.getLogger(S3FileDestination.class);

    private enum State { READY, OPEN, COMMITTED, ABORTED }

    private final S3Client s3;
    private final String bucket;
    private final String key;
    private final int partSize;

    private State state = State.READY;
    private S3UploadStream stream;

    S3FileDestination(S3Client s3, String bucket, String key, int partSize) {
        this.s3 = s3;
        this.bucket = bucket;
        this.key = key;
        this.partSize = partSize;
    }

    @Override
    public synchronized OutputStream open() {
        if (state != State.READY)
            throw new IllegalStateException("open() called twice, or after commit/abort/close: state=" + state);
        stream = new S3UploadStream(s3, bucket, key, partSize);
        state = State.OPEN;
        return stream;
    }

    @Override
    public synchronized PublishedArtifact commit() {
        if (state != State.OPEN)
            throw new IllegalStateException("commit() requires an open, uncommitted destination: state=" + state);
        stream.close();
        try {
            return committed(stream.finish());
        } catch (RuntimeException e) {
            boolean unread = false;
            if (stream.asked() && mayBeThere(e)) {
                try {
                    Optional<S3UploadStream.Published> mine = stream.mine();
                    if (mine.isPresent()) {
                        LOG.infof("S3 destination: s3://%s/%s is this run's own, the store's answer was lost (%s): delivered",
                            bucket, key, S3Failure.describe(e));
                        return committed(mine.get());
                    }
                } catch (RuntimeException notGivenBack) {
                    unread = true;
                }
            }
            state = State.ABORTED;
            stream.abortUpload();
            if (isCollision(e)) {
                throw new FileDestinationCollisionException(
                    "S3 destination: s3://" + bucket + "/" + key + " already exists — " + (unread
                        ? "it may be this run's own file, whose answer was lost: the store does not give it back to tell."
                            + " Look at it before you send it again"
                        : "refusing to overwrite a previously delivered artifact") + " (" + S3Failure.describe(e) + ")", e);
            }
            // A 409 ConditionalRequestConflict lands here too: a concurrent conditional write is in
            // flight, nothing is delivered yet, so it is an ordinary failure, not a collision.
            throw new FileDestinationException(S3UploadStream.fault(e),
                "S3 destination: publishing s3://" + bucket + "/" + key + " failed ("
                    + S3Failure.describe(e) + uploadIdSuffix() + ")", e);
        }
    }

    private PublishedArtifact committed(S3UploadStream.Published published) {
        state = State.COMMITTED;
        return new PublishedArtifact("s3", "s3://" + bucket + "/" + key, published.versionId(), published.etag());
    }

    /**
     * Whether the object may be under the key after {@code e} all the same (#2898): one is there, no answer came, or the
     * upload the client completes again by itself is no longer known to the store, which completed it ({@code 404 NoSuchUpload}).
     */
    private static boolean mayBeThere(RuntimeException e) {
        return isCollision(e) || S3UploadStream.fault(e) == FileDestinationException.Fault.UNREACHABLE
            || e instanceof AwsServiceException ase && ase.statusCode() == 404;
    }

    /** {@code 412 PreconditionFailed} is the store refusing {@code If-None-Match: *} because the
     *  key already holds an object — told apart by status, never by parsing a message. */
    private static boolean isCollision(RuntimeException e) {
        return e instanceof AwsServiceException ase && ase.statusCode() == 412;
    }

    private String uploadIdSuffix() {
        return stream.uploadId() == null ? "" : ", uploadId=" + stream.uploadId();
    }

    @Override
    public synchronized void abort() {
        if (state == State.ABORTED) return;
        if (state == State.COMMITTED)
            throw new IllegalStateException("abort() called after commit() already published the artifact");
        if (stream != null) {
            stream.close();
            stream.abortUpload();
        }
        state = State.ABORTED;
    }

    @Override
    public synchronized Optional<PublishedArtifact> existing(long byteCount, String sha256Hex) {
        return existing(s3, bucket, key, byteCount, sha256Hex);
    }

    static Optional<PublishedArtifact> existing(S3Client s3, String bucket, String key, long byteCount, String sha256Hex) {
        try (ResponseInputStream<GetObjectResponse> in = s3.getObject(b -> b.bucket(bucket).key(key))) {
            GetObjectResponse object = in.response();
            if (object.contentLength() != byteCount || !SameBytes.holds(in, byteCount, sha256Hex)) {
                in.abort();   // closing would read the rest of it
                return Optional.empty();
            }
            return Optional.of(new PublishedArtifact("s3", "s3://" + bucket + "/" + key, object.versionId(), object.eTag()));
        } catch (IOException broken) {
            throw new FileDestinationException(FileDestinationException.Fault.UNREACHABLE,
                "S3 destination: reading s3://" + bucket + "/" + key + " back to compare it failed", broken);
        } catch (RuntimeException unread) {
            if (unread instanceof AwsServiceException answer && answer.statusCode() == 404)
                throw new FileDestinationException(FileDestinationException.Fault.UNREACHABLE, "S3 destination: s3://" + bucket
                    + "/" + key + " had an object and it is gone: the key is free, to try again", unread);
            if (S3UploadStream.fault(unread) == FileDestinationException.Fault.UNREACHABLE)
                throw new FileDestinationException(FileDestinationException.Fault.UNREACHABLE, "S3 destination: reading s3://"
                    + bucket + "/" + key + " back to compare it failed (" + S3Failure.describe(unread) + ")", unread);
            LOG.infof("S3 destination: the store does not give s3://%s/%s back to compare it (%s)", bucket, key,
                S3Failure.describe(unread));
            return Optional.empty();
        }
    }

    @Override
    public synchronized void close() {
        try {
            if (state != State.COMMITTED) abort();
        } finally {
            s3.close();
        }
    }

    /** The multipart upload behind the open stream, or {@code null} — for the ITs' cleanup
     *  assertions. */
    synchronized String uploadId() {
        return stream == null ? null : stream.uploadId();
    }
}

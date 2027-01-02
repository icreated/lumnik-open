package io.lumnik.hub.export.destination.s3;

import io.lumnik.common.error.Throwables;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.exceptions.TransientFailureException;
import io.lumnik.hub.connector.rest.OutboundFailure;
import io.lumnik.hub.connector.transport.s3.S3Failure;
import io.lumnik.hub.export.destination.FileDestinationException;
import io.lumnik.hub.export.destination.FileDestinationException.Fault;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Buffers one part in memory and owns the multipart upload that, until committed, is the S3
 * equivalent of the SFTP {@code .part} file: its parts are never visible under the final key.
 * Memory is one {@code byte[partSize]} plus the list of part records, whatever the export size.
 *
 * <p>A full buffer is flushed lazily — only when the next byte arrives — so a stream of exactly
 * {@code partSize} bytes stays single-part and {@link #finish()} publishes it with one
 * {@code PutObject}, never with a multipart upload that ends in an empty part.
 *
 * <p>{@link #close()} publishes nothing: only {@link #finish()}, called by
 * {@link S3FileDestination#commit()}, ever makes the final key appear.
 *
 * <p>A write this stream refuses — closed, too large, a part the store would not take — throws
 * the unchecked {@link FileDestinationException}, like {@code open()}/{@code commit()} do, so a
 * caller tells an upload failure from a failure of whatever produced the bytes by type alone.
 */
class S3UploadStream extends OutputStream {

    static final int DEFAULT_PART_SIZE = 8 * 1024 * 1024;
    static final int MIN_PART_SIZE = 5 * 1024 * 1024;
    static final int MAX_PARTS = 10_000;
    static final int PART_ATTEMPTS = 3;

    /** The object's metadata that says which upload wrote it (#2898): see {@link #mine}. */
    private static final String MARK = "lumnik-upload";

    /** What a successful {@link #finish()} got back from the store. */
    record Published(String etag, String versionId) {}

    private final S3Client s3;
    private final String bucket;
    private final String key;
    private final byte[] buffer;
    private final List<CompletedPart> parts = new ArrayList<>();
    /** This upload's own, never another's, whatever bytes the other holds. */
    private final String mark = UUID.randomUUID().toString();

    private int filled;
    private String uploadId;
    private boolean asked;
    private boolean closed;

    S3UploadStream(S3Client s3, String bucket, String key, int partSize) {
        if (partSize < MIN_PART_SIZE)
            throw new IllegalArgumentException("S3 part size must be at least " + MIN_PART_SIZE + " bytes: " + partSize);
        this.s3 = s3;
        this.bucket = bucket;
        this.key = key;
        this.buffer = new byte[partSize];
    }

    @Override
    public void write(int b) {
        ensureWritable();
        if (filled == buffer.length) flushFullBuffer();
        buffer[filled++] = (byte) b;
    }

    @Override
    public void write(byte[] b, int off, int len) {
        ensureWritable();
        Objects.checkFromIndexSize(off, len, b.length);
        while (len > 0) {
            if (filled == buffer.length) flushFullBuffer();
            int n = Math.min(len, buffer.length - filled);
            System.arraycopy(b, off, buffer, filled, n);
            filled += n;
            off += n;
            len -= n;
        }
    }

    private void ensureWritable() {
        if (closed) throw new FileDestinationException("S3 destination stream for s3://" + bucket + "/" + key + " is closed");
    }

    /** A byte is waiting behind a full buffer, so at least one more part will follow this one:
     *  flushing part 10,000 here would leave the export needing part 10,001. */
    private void flushFullBuffer() {
        if (parts.size() >= MAX_PARTS - 1)
            throw new FileDestinationException(Fault.DOCUMENT, "export exceeds the S3 destination's maximum size ("
                + MAX_PARTS + " parts of " + buffer.length + " bytes) for s3://" + bucket + "/" + key, null);
        try {
            uploadBufferAsPart();
        } catch (RuntimeException e) {
            // Not only SdkException: a timed-out attempt can surface as an UncheckedIOException.
            throw new FileDestinationException(fault(e), "S3 destination: part upload to s3://" + bucket + "/" + key
                + " failed (" + S3Failure.describe(e) + ", uploadId=" + uploadId + ")", e);
        }
    }

    /** Creates the multipart upload on first use — with SHA-256 declared up front, since S3 keeps
     *  part checksums only when the algorithm is set at creation — then sends the buffer as the
     *  next part with its own checksum, and records it for the complete call. */
    private void uploadBufferAsPart() {
        if (uploadId == null) {
            uploadId = s3.createMultipartUpload(r -> r.bucket(bucket).key(key)
                .checksumAlgorithm(ChecksumAlgorithm.SHA256).metadata(Map.of(MARK, mark))).uploadId();
        }
        int partNumber = parts.size() + 1;
        String checksum = base64(sha256(buffer, filled));
        UploadPartResponse response = uploadPartWithRetry(partNumber, checksum);
        parts.add(CompletedPart.builder()
            .partNumber(partNumber).eTag(response.eTag()).checksumSHA256(checksum).build());
        filled = 0;
    }

    /**
     * The SDK's retry loop only catches {@code SdkException | IOException}, and the URL-connection
     * client raises a dropped socket as an {@link UncheckedIOException}, so that failure reaches
     * here without a single SDK retry (#744). Re-sending a part is idempotent — same upload id,
     * same part number — so it is retried here; a store answer is left to the SDK.
     */
    private UploadPartResponse uploadPartWithRetry(int partNumber, String checksum) {
        for (int attempt = 1; ; attempt++) {
            try {
                return s3.uploadPart(r -> r.bucket(bucket).key(key)
                        .uploadId(uploadId).partNumber(partNumber).checksumSHA256(checksum),
                    bufferedBody());
            } catch (UncheckedIOException e) {
                if (attempt == PART_ATTEMPTS) throw e;
            }
        }
    }

    /**
     * Publishes the key, refusing to overwrite an existing one ({@code If-None-Match: *}). SDK
     * failures propagate unwrapped so the caller can tell a {@code 412} apart by status code.
     */
    Published finish() {
        if (uploadId == null) {
            byte[] digest = sha256(buffer, filled);
            asked = true;
            PutObjectResponse response = s3.putObject(r -> r.bucket(bucket).key(key)
                    .ifNoneMatch("*")
                    .checksumSHA256(base64(digest))
                    .metadata(Map.of("lumnik-sha256", HexFormat.of().formatHex(digest), MARK, mark)),
                bufferedBody());
            return new Published(response.eTag(), response.versionId());
        }
        if (filled > 0) uploadBufferAsPart();
        asked = true;
        CompleteMultipartUploadResponse response = s3.completeMultipartUpload(r -> r.bucket(bucket).key(key)
            .uploadId(uploadId)
            .ifNoneMatch("*")
            .multipartUpload(m -> m.parts(parts)));
        return new Published(response.eTag(), response.versionId());
    }

    /** Whether the store was asked to publish the object: before that, nothing of this upload is under the key. */
    boolean asked() {
        return asked;
    }

    /**
     * #2898: what this upload published when the object under the key carries its mark: the store wrote it and its answer
     * was lost, so the client, trying again by itself, met it. Empty when it is another's. A store that does not
     * give it back (a write-only account, no answer, gone since) says nothing of whose it is: its failure is thrown.
     */
    Optional<Published> mine() {
        HeadObjectResponse there = s3.headObject(r -> r.bucket(bucket).key(key));
        return mark.equals(there.metadata().get(MARK)) ? Optional.of(new Published(there.eTag(), there.versionId()))
            : Optional.empty();
    }

    /** Best-effort: discards the parts of the upload this instance owns. A cleanup failure must
     *  never mask the primary failure that triggered it. */
    void abortUpload() {
        if (uploadId == null) return;
        try {
            s3.abortMultipartUpload(r -> r.bucket(bucket).key(key).uploadId(uploadId));
        } catch (RuntimeException _) {
        }
    }

    /** The multipart upload this stream created, or {@code null} while everything still fits in
     *  the buffer. */
    String uploadId() {
        return uploadId;
    }

    @Override
    public void close() {
        closed = true;
    }

    /** {@code fromByteBuffer} takes its own copy, so the buffer is free to refill afterwards. */
    private RequestBody bufferedBody() {
        return RequestBody.fromByteBuffer(ByteBuffer.wrap(buffer, 0, filled));
    }

    /**
     * Whose failure an S3 call is (#2234). A store that failed or asks to slow down (5xx, 408, 429, and the error codes
     * S3 answers with a 400 for a request that timed out or was throttled), a concurrent conditional write still in
     * flight (409), or no answer at all is unreachable — except a certificate the hub does not trust, which fails the
     * same way every time. Any other answer about the request, the bucket or the account (a redirect to another region,
     * 400, 403, 404…) is the configuration's.
     */
    static Fault fault(RuntimeException e) {
        if (!(e instanceof AwsServiceException ase)) {
            // no answer: the hub's own refusal of an address or a secret (the client judges each connection), a
            // certificate it does not trust, or the network
            for (Throwable t : Throwables.causeChain(e)) {
                switch (t) {
                    case TransientFailureException transientFailure -> { return Fault.UNREACHABLE; }
                    case ConnectorException refused -> { return Fault.REFUSED; }
                    default -> { }
                }
            }
            return OutboundFailure.isCertificateRefusal(e) ? Fault.REFUSED : Fault.UNREACHABLE;
        }
        int status = ase.statusCode();
        String code = ase.awsErrorDetails() == null ? null : ase.awsErrorDetails().errorCode();
        boolean transientAnswer = status >= 500 || status == 408 || status == 409 || status == 429
            || (code != null && TRANSIENT_CODES.contains(code));
        return transientAnswer || status < 300 ? Fault.UNREACHABLE : Fault.REFUSED;
    }

    private static final Set<String> TRANSIENT_CODES =
        Set.of("RequestTimeout", "SlowDown", "Throttling", "ThrottlingException", "RequestLimitExceeded");

    private static byte[] sha256(byte[] bytes, int length) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(bytes, 0, length);
            return digest.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String base64(byte[] digest) {
        return Base64.getEncoder().encodeToString(digest);
    }
}

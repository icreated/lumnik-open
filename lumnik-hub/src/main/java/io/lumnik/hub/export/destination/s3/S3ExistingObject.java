package io.lumnik.hub.export.destination.s3;

import io.lumnik.hub.export.destination.FileDestination;
import io.lumnik.hub.export.destination.FileDestinationCollisionException;
import io.lumnik.hub.export.destination.PublishedArtifact;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.OutputStream;
import java.util.Optional;

/**
 * A key that already holds an object, for a run that follows one the hub lost (#2843): nothing is uploaded, the commit is
 * the collision the pre-check found, and the object's bytes can be compared.
 */
final class S3ExistingObject implements FileDestination {

    private final S3Client s3;
    private final String bucket;
    private final String key;
    private final FileDestinationCollisionException taken;

    S3ExistingObject(S3Client s3, String bucket, String key, FileDestinationCollisionException taken) {
        this.s3 = s3;
        this.bucket = bucket;
        this.key = key;
        this.taken = taken;
    }

    @Override
    public OutputStream open() {
        return OutputStream.nullOutputStream();
    }

    @Override
    public PublishedArtifact commit() {
        throw taken;
    }

    @Override
    public void abort() {}

    @Override
    public Optional<PublishedArtifact> existing(long byteCount, String sha256Hex) {
        return S3FileDestination.existing(s3, bucket, key, byteCount, sha256Hex);
    }

    @Override
    public void close() {
        s3.close();
    }
}

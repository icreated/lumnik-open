package io.lumnik.hub.export.destination.s3;

import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.exceptions.TransientFailureException;
import io.lumnik.hub.connector.secret.SecretRefs;
import io.lumnik.hub.connector.transport.s3.S3Clients;
import io.lumnik.hub.connector.transport.s3.S3Failure;
import io.lumnik.hub.export.AuthoredFailure;
import io.lumnik.hub.export.destination.FileDestination;
import io.lumnik.hub.export.destination.FileDestinationCollisionException;
import io.lumnik.hub.export.destination.FileDestinationException;
import io.lumnik.hub.export.destination.FileDestinationException.Fault;
import io.lumnik.hub.export.destination.FileDestinationFactory;
import io.lumnik.hub.outbound.OutboundAddress;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Map;

import static io.lumnik.hub.export.destination.FileDestinationFactory.required;

/**
 * Builds one S3 destination per call, with the same client wiring as the reader side
 * ({@link S3Clients}). The pre-check is eager, like the SFTP factory's connect: one
 * {@code HeadObject} on the final key, so an obvious collision or a broken endpoint surfaces at
 * build time, before any row has been read from the entity being exported.
 *
 * <p>The pre-check is advisory. The guarantee is the conditional commit ({@code If-None-Match: *});
 * the {@code HeadObject} only narrows the window on a store that ignores it. A {@code 403} proceeds,
 * because a least-privilege, write-only partner bucket answers {@code 403} for an absent key too.
 */
@ApplicationScoped
public class S3FileDestinationFactory implements FileDestinationFactory {

    private final SecretRefs secrets;
    private final OutboundAddress addresses;
    private final int partSize;

    @Inject
    public S3FileDestinationFactory(SecretRefs secrets, OutboundAddress addresses) {
        this(secrets, addresses, S3UploadStream.DEFAULT_PART_SIZE);
    }

    /** Test seam: the ITs lower the part size to S3's 5 MiB minimum. */
    S3FileDestinationFactory(SecretRefs secrets, OutboundAddress addresses, int partSize) {
        this.secrets = secrets;
        this.addresses = addresses;
        this.partSize = partSize;
    }

    @Override
    public String kind() {
        return "s3";
    }

    /** Endpoint (none is AWS's own), region as the client resolves it, bucket and the key as it is joined. */
    @Override
    public String address(Map<String, Object> cfg) {
        Object endpoint = cfg.get("endpoint");
        return (endpoint == null ? "" : endpoint((String) endpoint)) + "\n" + S3Clients.region(cfg) + "\n"
            + required(cfg, "S3", "bucket")
            + "\n" + resolveKey((String) cfg.getOrDefault("prefix", ""), required(cfg, "S3", "filename"));
    }

    /**
     * An endpoint as the service it reaches (#2242): scheme and host case-folded, the scheme's default port written or
     * not, a trailing slash or none — one address, so a re-apply that only respells it never sends the same bytes again.
     * Anything else stays as written: another port, scheme or path is another service. One that does not parse is kept
     * whole; the client refuses it at the run.
     */
    static String endpoint(String endpoint) {
        URI uri;
        try {
            uri = new URI(endpoint);
        } catch (URISyntaxException e) {
            return endpoint;
        }
        if (uri.getScheme() == null || uri.getHost() == null) return endpoint;
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (port == ("https".equals(scheme) ? 443 : "http".equals(scheme) ? 80 : -2)) port = -1;
        String path = uri.getRawPath() == null ? "" : uri.getRawPath().replaceAll("/+$", "");
        return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (port == -1 ? "" : ":" + port) + path;
    }

    @Override
    public FileDestination build(Map<String, Object> cfg) {
        return build(cfg, false);
    }

    @Override
    public FileDestination buildAfterLost(Map<String, Object> cfg) {
        return build(cfg, true);
    }

    private FileDestination build(Map<String, Object> cfg, boolean afterLost) {
        String bucket = required(cfg, "S3", "bucket");
        String key = resolveKey((String) cfg.getOrDefault("prefix", ""), required(cfg, "S3", "filename"));

        S3Client s3;
        try {
            s3 = S3Clients.build(cfg, secrets, addresses);
        } catch (RuntimeException e) {
            throw new FileDestinationException(fault(e), "S3 destination: " + reason(e), e);
        }
        try {
            precheck(s3, bucket, key);
        } catch (FileDestinationCollisionException taken) {
            if (afterLost) return new S3ExistingObject(s3, bucket, key, taken);
            s3.close();
            throw taken;
        } catch (RuntimeException e) {
            s3.close();
            throw e;
        }
        return new S3FileDestination(s3, bucket, key, partSize);
    }

    /** The export side treats {@code prefix} as a folder: {@code customers} and {@code customers/}
     *  both publish {@code customers/x.csv}. A leading {@code /} is refused — {@code /x.csv} is a
     *  different S3 key from {@code x.csv}, a split no partner expects — and under a prefix it would
     *  become {@code customers//x.csv}, so the filename is checked on its own before the join. */
    public static String resolveKey(String prefix, String filename) {
        if (filename.startsWith("/"))
            throw new FileDestinationException(Fault.REFUSED, "S3 destination: filename " + filename
                + " starts with '/' — refusing to publish under a leading-slash key", null);
        String key = Text.blank(prefix)
            ? filename
            : (prefix.endsWith("/") ? prefix : prefix + "/") + filename;
        if (key.startsWith("/"))
            throw new FileDestinationException(Fault.REFUSED, "S3 destination: key " + key
                + " starts with '/' — refusing to publish under a leading-slash key", null);
        return key;
    }

    /**
     * Building a client reads the secrets and judges the endpoint, and does no other I/O (#2234): an address that does
     * not resolve yet is the network's, everything else — a secret missing or not served, an address refused — is
     * the configuration's.
     */
    static Fault fault(RuntimeException failure) {
        return failure instanceof TransientFailureException ? Fault.UNREACHABLE : Fault.REFUSED;
    }

    /** Our own sentences as written (they name {@code _env} keys, never a value); another's in fixed words (#2258). */
    static String reason(RuntimeException failure) {
        return failure instanceof AuthoredFailure
            ? failure.getMessage()
            : "the client could not be built";
    }

    /** 200 → collision; 404 / 403 → proceed; anything else → failure. */
    static void precheck(S3Client s3, String bucket, String key) {
        try {
            s3.headObject(r -> r.bucket(bucket).key(key));
        } catch (RuntimeException e) {
            if (e instanceof AwsServiceException ase && (ase.statusCode() == 404 || ase.statusCode() == 403))
                return;
            throw new FileDestinationException(S3UploadStream.fault(e), "S3 destination: pre-check of s3://" + bucket + "/" + key
                + " failed (" + S3Failure.describe(e) + ")", e);
        }
        throw new FileDestinationCollisionException("S3 destination: s3://" + bucket + "/" + key
            + " already exists — refusing to overwrite a previously delivered artifact", null);
    }
}

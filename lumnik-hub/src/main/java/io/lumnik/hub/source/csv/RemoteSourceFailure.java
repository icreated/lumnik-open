package io.lumnik.hub.source.csv;

import io.lumnik.common.error.Throwables;
import io.lumnik.hub.connector.csv.TransportReadFailure;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.SourceUnreachableException;
import io.lumnik.hub.connector.runtime.RunFailureText;
import io.lumnik.hub.connector.transport.sftp.SftpAuthRefusedException;
import io.lumnik.hub.connector.transport.sftp.SftpConnectFailedException;
import io.lumnik.hub.connector.transport.sftp.SftpReadFailedException;
import software.amazon.awssdk.core.exception.SdkException;

import java.util.List;

/**
 * A one-shot ingest whose remote source failed (#2853), in the sentence a connector's run stores for the same failure
 * ({@link RunFailureText}). The door answers {@code 400} when the command is to correct — a secret, a key, a fingerprint, an
 * address — and {@code 502} when the source did not answer, refused, or stopped halfway. A failure of the hub's own is
 * neither, and passes as it is.
 */
public final class RemoteSourceFailure extends RuntimeException {

    /** What the source did, refused credentials included: the hub cannot tell a wrong password from an account closed there. */
    private static final List<Class<? extends Exception>> OF_THE_SOURCE = List.of(SourceUnreachableException.class,
        SftpConnectFailedException.class, SftpAuthRefusedException.class, SftpReadFailedException.class,
        TransportReadFailure.class, SdkException.class);

    private final int status;

    private RemoteSourceFailure(int status, Throwable cause) {
        super(RunFailureText.of(cause), cause);
        this.status = status;
    }

    public int status() {
        return status;
    }

    /** {@code failure} as the door says it, or itself when it is not the source's. */
    static RuntimeException of(RuntimeException failure) {
        // A configuration refused as itself has its door already, a 400 with its own words.
        if (failure instanceof ConfigValidationException || RunFailureText.interrupted(failure)) return failure;
        List<Throwable> chain = Throwables.causeChain(failure);
        if (chain.stream().anyMatch(ConfigValidationException.class::isInstance)) return new RemoteSourceFailure(400, failure);
        return chain.stream().anyMatch(t -> OF_THE_SOURCE.stream().anyMatch(type -> type.isInstance(t)))
            ? new RemoteSourceFailure(502, failure) : failure;
    }
}

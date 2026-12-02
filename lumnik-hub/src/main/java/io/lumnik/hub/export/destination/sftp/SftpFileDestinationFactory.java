package io.lumnik.hub.export.destination.sftp;

import io.lumnik.common.error.Throwables;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.exceptions.TransientFailureException;
import io.lumnik.hub.connector.rest.OutboundFailure;
import io.lumnik.hub.connector.secret.SecretRefs;
import io.lumnik.hub.connector.transport.sftp.SftpAuthMethod;
import io.lumnik.hub.connector.transport.sftp.SftpAuthRefusedException;
import io.lumnik.hub.connector.transport.sftp.SftpConnection;
import io.lumnik.hub.connector.transport.sftp.SftpConnectionFactory;
import io.lumnik.hub.connector.transport.sftp.SftpHostKeyRefusedException;
import io.lumnik.hub.connector.transport.sftp.SftpKeyUnreadableException;
import io.lumnik.hub.export.AuthoredFailure;
import io.lumnik.hub.export.destination.FileDestination;
import io.lumnik.hub.export.destination.FileDestinationException;
import io.lumnik.hub.export.destination.FileDestinationException.Fault;
import io.lumnik.hub.export.destination.FileDestinationFactory;
import io.lumnik.hub.outbound.OutboundAddress;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Locale;
import java.util.Map;

import static io.lumnik.hub.export.destination.FileDestinationFactory.required;

/**
 * Builds one connected, authenticated SFTP destination per call — the connection is eager, not
 * lazy like the reader side's {@code ensureConnected()}, so a bad host key or bad credential
 * surfaces at build time, before any row has been read from the entity being exported.
 *
 * <p>Host-key verification is always strict: unlike the reader side, an export destination has no
 * {@code strict_host_key:false} escape hatch. A {@code kind:Export} manifest's
 * {@code host_key_fingerprint} is itself a required field
 * ({@code ExportManifestParser.parseSftp}), so there is never a declared-but-unchecked state to
 * fall back from.
 */
@ApplicationScoped
public class SftpFileDestinationFactory implements FileDestinationFactory {

    private final SecretRefs secrets;
    private final OutboundAddress addresses;

    @Inject
    public SftpFileDestinationFactory(SecretRefs secrets, OutboundAddress addresses) {
        this.secrets = secrets;
        this.addresses = addresses;
    }

    @Override
    public String kind() {
        return "sftp";
    }

    /** The port the connection uses: 22 when the destination names none. */
    static int port(Map<String, Object> cfg) {
        return ((Number) cfg.getOrDefault("port", 22)).intValue();
    }

    /** Host (a DNS name is case-blind, so lower-cased), port, user and path template: where the file lands. */
    @Override
    public String address(Map<String, Object> cfg) {
        return required(cfg, "SFTP", "host").toLowerCase(Locale.ROOT) + "\n" + port(cfg) + "\n"
            + required(cfg, "SFTP", "user") + "\n" + required(cfg, "SFTP", "path");
    }

    @Override
    public FileDestination build(Map<String, Object> cfg) {
        String host = required(cfg, "SFTP", "host");
        int port = port(cfg);
        String user = required(cfg, "SFTP", "user");
        String finalPath = required(cfg, "SFTP", "path");
        String hostKeyFingerprint = required(cfg, "SFTP", "host_key_fingerprint");

        try {
            SftpAuthMethod auth = SftpAuthMethod.fromConfig(cfg, secrets);
            SftpConnection connection =
                SftpConnectionFactory.connect(addresses, host, port, user, auth, true, hostKeyFingerprint);
            return new SftpFileDestination(connection, finalPath);
        } catch (RuntimeException e) {
            throw new FileDestinationException(fault(e), reason(e, host + ":" + port, user), e);
        }
    }

    /**
     * Whose failure a connect is (#2234), read down the cause chain (the connect wraps what it met): one the hub already
     * calls transient (an address that does not resolve yet) is the network's; a refused secret, address, host key or
     * private key, or credentials the server turned down, are the configuration's; anything else — a refused
     * connection, a timeout, a server that hung up — is unreachable.
     */
    static Fault fault(RuntimeException failure) {
        for (Throwable t : Throwables.causeChain(failure)) {
            switch (t) {
                case TransientFailureException transientFailure -> { return Fault.UNREACHABLE; }
                case ConnectorException refused -> { return Fault.REFUSED; }
                case SftpAuthRefusedException refused -> { return Fault.REFUSED; }
                default -> { }
            }
        }
        return Fault.UNREACHABLE;
    }

    /**
     * Our own sentence, never the SSH library's: it names the server and the fix, never a secret. It serves every
     * Export — a scheduled one has no queue to resume, so the queue's own gesture is {@code lm export status}'s to add.
     * A run keeps 200 characters of a reason: the fix at the end must survive a long host name.
     */
    static String reason(RuntimeException failure, String where, String user) {
        for (Throwable t : Throwables.causeChain(failure)) {
            switch (t) {
                case SftpHostKeyRefusedException hostKey -> {
                    return "SFTP destination: " + where + " presented host key " + hostKey.presented()
                        + ", not the declared one: confirm it, then apply the Export with it";
                }
                case SftpAuthRefusedException credentials -> {
                    return "SFTP destination: " + where + " refused user " + user + " — fix its secret (lm secret set)";
                }
                case SftpKeyUnreadableException key -> {
                    return "SFTP destination: the private key its key_env names cannot be read — fix the secret "
                        + "(lm secret set)";
                }
                case AuthoredFailure authored -> { return "SFTP destination: " + t.getMessage(); }
                case TransientFailureException transientFailure -> { }
                case ConnectorException refused -> {
                    return "SFTP destination: " + where + " refused the configuration";
                }
                default -> { }
            }
        }
        return "SFTP destination: " + where + " is unreachable (" + OutboundFailure.describe(failure) + ")";
    }
}

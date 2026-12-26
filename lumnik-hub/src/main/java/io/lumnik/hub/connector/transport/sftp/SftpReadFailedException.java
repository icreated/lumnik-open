package io.lumnik.hub.connector.transport.sftp;

import io.lumnik.common.error.Throwables;
import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.rest.OutboundFailure;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;

/**
 * An SFTP list, stat or open that failed on a connected session, said in the hub's words: the operation, the path the
 * manifest names, then the server's SFTP status when it says something an operator acts on, else the failure's kind —
 * never the SSH library's message (#2683). Authored: the run stores it as written; the cause reaches the hub's log.
 */
public class SftpReadFailedException extends ConnectorException implements AuthoredRunFailure {

    SftpReadFailedException(String operation, String path, Exception cause) {
        super("SFTP " + operation + " failed for " + path + ": " + why(cause), cause);
    }

    private static String why(Exception cause) {
        for (Throwable t : Throwables.causeChain(cause)) {
            // a status the server answered; NO_CONNECTION and CONNECTION_LOST say the session is gone, its kind below
            if (t instanceof SftpException sftp && SftpFileSource.answered(sftp)) {
                return switch (sftp.getStatus()) {
                    case SftpConstants.SSH_FX_PERMISSION_DENIED -> "permission denied";
                    case SftpConstants.SSH_FX_NO_SUCH_FILE, SftpConstants.SSH_FX_NO_SUCH_PATH -> "no such file or folder";
                    default -> "the server refused it (SFTP status " + sftp.getStatus() + ")";
                };
            }
        }
        return OutboundFailure.describe(cause);
    }
}

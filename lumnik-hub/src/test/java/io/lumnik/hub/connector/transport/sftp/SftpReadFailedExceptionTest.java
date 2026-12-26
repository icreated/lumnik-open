package io.lumnik.hub.connector.transport.sftp;

import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** #2683: an SFTP list, stat or open that failed says the server's status an operator acts on, never MINA's text. */
class SftpReadFailedExceptionTest {

    static Stream<Arguments> failures() {
        return Stream.of(
            Arguments.of(new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "Permission denied: /upload as lumi"), "permission denied"),
            Arguments.of(new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "No such file: /upload/x.csv"), "no such file or folder"),
            Arguments.of(new SftpException(SftpConstants.SSH_FX_FAILURE, "Failure at 10.0.0.5"), "the server refused it (SFTP status 4)"),
            Arguments.of(new IOException("Connection reset by peer at 10.0.0.5:22"), "I/O error"),
            // a session gone is not the server's refusal: its kind, never "the server refused it"
            Arguments.of(new SftpException(SftpConstants.SSH_FX_CONNECTION_LOST, "Connection lost to 10.0.0.5"), "I/O error"),
            // readDir's iterator: the status found under its unchecked wrapper (a folder the user may not read)
            Arguments.of(new UncheckedIOException(new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "Permission denied")),
                "permission denied"));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("failures")
    void anSftpFailureIsSaidByTheServersStatusNeverTheLibrarysText(Exception cause, String said) {
        var failed = new SftpReadFailedException("list", "/upload", cause);

        assertThat(failed).hasMessage("SFTP list failed for /upload: " + said);
        assertThat(failed.getMessage()).doesNotContain("10.0.0.5").doesNotContain("lumi");
    }
}

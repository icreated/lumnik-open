package io.lumnik.hub.connector.csv;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * A write of a remote file's local copy that failed (a full disk, say): the hub's, told apart from the transport's
 * reads during the first window's download (#2680). Twin of {@link TransportReadFailure}.
 */
final class LocalCopyFailure extends IOException {

    private LocalCopyFailure(IOException cause) {
        super(cause);
    }

    /** {@code out}, the local copy's stream, its failures marked; bulk writes stay bulk. */
    static OutputStream marking(OutputStream out) {
        return new FilterOutputStream(out) {
            @Override public void write(int b) throws IOException {
                try {
                    out.write(b);
                } catch (IOException e) {
                    throw new LocalCopyFailure(e);
                }
            }

            @Override public void write(byte[] b, int off, int len) throws IOException {
                try {
                    out.write(b, off, len);
                } catch (IOException e) {
                    throw new LocalCopyFailure(e);
                }
            }

            @Override public void close() throws IOException {
                try {
                    out.close();
                } catch (IOException e) {
                    throw new LocalCopyFailure(e);
                }
            }
        };
    }
}

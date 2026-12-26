package io.lumnik.hub.connector.csv;

import io.lumnik.common.error.Throwables;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

/**
 * A read of a remote transport's stream that failed (#2680): told apart from the file's CSV, which a resumed window
 * parses straight from that stream. A transport that dropped is never the file's: the read fails and the cursor stays,
 * where a quote that broke the file would end it (#2682).
 */
final class TransportReadFailure extends IOException {

    private TransportReadFailure(IOException cause) {
        super(cause);
    }

    /** {@code in}, a transport's stream, its read and close failures marked. */
    static InputStream marking(InputStream in) {
        return new FilterInputStream(in) {
            @Override public int read() throws IOException {
                try {
                    return super.read();
                } catch (IOException e) {
                    throw new TransportReadFailure(e);
                }
            }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                try {
                    return super.read(b, off, len);
                } catch (IOException e) {
                    throw new TransportReadFailure(e);
                }
            }

            @Override public void close() throws IOException {
                try {
                    super.close();
                } catch (IOException e) {
                    throw new TransportReadFailure(e);
                }
            }
        };
    }

    /**
     * Commons CSV's wrapper of a record it could not read: rethrown when what it wraps is a transport that dropped,
     * wherever in its chain — a wrapping layer more must never turn a drop back into a desync, the file then archived.
     */
    static void rethrowIfDropped(UncheckedIOException unread) throws TransportReadFailure {
        for (Throwable t : Throwables.causeChain(unread)) {
            if (t instanceof TransportReadFailure dropped) throw dropped;
        }
    }
}

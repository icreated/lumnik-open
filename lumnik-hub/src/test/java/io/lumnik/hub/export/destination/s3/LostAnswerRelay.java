package io.lumnik.hub.export.destination.s3;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stands between the client and a store on loopback (#2898): the store gets every byte, and the answer to the first
 * request whose first line starts with {@code method} and holds {@code mark} never comes back, the connection closed
 * once the store has answered.
 */
final class LostAnswerRelay implements AutoCloseable {

    private final ServerSocket door;
    private final int store;
    private final String method;
    private final String mark;
    /** How many answers were lost: one, once the request came. */
    final AtomicInteger lost = new AtomicInteger();

    LostAnswerRelay(int store, String method, String mark) throws IOException {
        this.door = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        this.store = store;
        this.method = method;
        this.mark = mark;
        Thread.ofVirtual().start(this::accept);
    }

    String endpoint() {
        return "http://127.0.0.1:" + door.getLocalPort();
    }

    private void accept() {
        while (!door.isClosed()) {
            try {
                Socket client = door.accept();
                Thread.ofVirtual().start(() -> relay(client));
            } catch (IOException closed) {
                return;
            }
        }
    }

    private void relay(Socket client) {
        try (client; Socket server = new Socket(InetAddress.getLoopbackAddress(), store)) {
            boolean[] loses = new boolean[1];
            Thread up = Thread.ofVirtual().start(() -> pump(client, server, loses));
            InputStream answers = server.getInputStream();
            OutputStream back = client.getOutputStream();
            byte[] chunk = new byte[65_536];
            for (int n = answers.read(chunk); n >= 0; n = answers.read(chunk)) {
                if (loses[0]) {
                    // "100 Continue" is no answer yet: the store has not read the body
                    if (new String(chunk, 0, n, StandardCharsets.ISO_8859_1).startsWith("HTTP/1.1 100")) {
                        back.write(chunk, 0, n);
                        continue;
                    }
                    lost.incrementAndGet();
                    return;
                }
                back.write(chunk, 0, n);
            }
            up.join();
        } catch (IOException | InterruptedException over) {
            // either end went: the connection is over
        }
    }

    private void pump(Socket client, Socket server, boolean[] loses) {
        try {
            InputStream asked = client.getInputStream();
            OutputStream forward = server.getOutputStream();
            byte[] chunk = new byte[65_536];
            for (int n = asked.read(chunk); n >= 0; n = asked.read(chunk)) {
                String line = new String(chunk, 0, Math.min(n, 2_048), StandardCharsets.ISO_8859_1).lines().findFirst().orElse("");
                if (lost.get() == 0 && line.startsWith(method + " ") && line.contains(mark)) loses[0] = true;
                forward.write(chunk, 0, n);
            }
            server.shutdownOutput();
        } catch (IOException over) {
            // as above
        }
    }

    @Override
    public void close() throws IOException {
        door.close();
    }
}

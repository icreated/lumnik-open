package io.lumnik.hub.export.run;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A destination that goes down and comes back on the same port, with no change to the Export (#2234, spec §14 14b).
 * Up, it forwards every connection both ways to {@code localhost:target}; down, nothing listens and every live
 * connection is cut, so a connect is refused at once. It starts down.
 */
final class TogglePort implements AutoCloseable {

    private final int target;
    private final int port;
    private final Set<Socket> live = ConcurrentHashMap.newKeySet();
    private ServerSocket listener;

    private TogglePort(int target, int port) {
        this.target = target;
        this.port = port;
    }

    static TogglePort to(int target) throws IOException {
        try (ServerSocket free = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            return new TogglePort(target, free.getLocalPort());
        }
    }

    int port() {
        return port;
    }

    synchronized void up() throws IOException {
        if (listener != null) return;
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
        listener = socket;
        Thread.startVirtualThread(() -> accept(socket));
    }

    synchronized void down() throws IOException {
        if (listener != null) listener.close();
        listener = null;
        for (Socket s : live) s.close();
        live.clear();
    }

    @Override
    public void close() throws IOException {
        down();
    }

    private void accept(ServerSocket socket) {
        try {
            while (true) {
                Socket client = socket.accept();
                Socket server = new Socket(InetAddress.getLoopbackAddress(), target);
                live.add(client);
                live.add(server);
                Thread.startVirtualThread(() -> pipe(client, server));
                Thread.startVirtualThread(() -> pipe(server, client));
            }
        } catch (IOException closed) {
            // down(): the listener is gone
        }
    }

    private void pipe(Socket from, Socket to) {
        try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
            in.transferTo(out);
        } catch (IOException cut) {
            // one side closed or was cut by down()
        } finally {
            try {
                from.close();
                to.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }
}

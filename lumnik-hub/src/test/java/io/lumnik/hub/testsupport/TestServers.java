package io.lumnik.hub.testsupport;

import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

/**
 * A test's own WireMock listens on the loopback, not the wildcard, where a local process holding the same port on
 * 127.0.0.1 (an IDE, a kind cluster's API server) would answer in its place (#2651).
 * {@code scripts/check-test-servers-loopback.py} holds every test server to it.
 */
public final class TestServers {

    private TestServers() {}

    /** WireMock on the loopback address, its port picked when it starts. */
    public static WireMockConfiguration onLoopback() {
        return WireMockConfiguration.options().dynamicPort().bindAddress(InetAddress.getLoopbackAddress().getHostAddress());
    }

    /**
     * A port nothing listens on, on the loopback or on every address. A ServerSocket sets SO_REUSEADDR on its own, and
     * with it macOS hands a loopback bind a port another process holds on the wildcard (Docker's published ports):
     * picked without it, such a port is passed over.
     */
    public static int closedPort() throws IOException {
        try (ServerSocket free = new ServerSocket()) {
            free.setReuseAddress(false);
            free.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            return free.getLocalPort();
        }
    }
}

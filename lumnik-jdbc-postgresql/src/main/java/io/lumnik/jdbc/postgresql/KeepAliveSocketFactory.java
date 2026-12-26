package io.lumnik.jdbc.postgresql;

import jdk.net.ExtendedSocketOptions;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketOption;
import javax.net.SocketFactory;

/**
 * Sockets on which the system itself notices a dead connection (#2741): after a minute of silence it asks the other end,
 * and closes the socket when four asks, 15 seconds apart, get no answer. A slow query is not a dead connection: its
 * server's system answers. pgjdbc's {@code tcpKeepAlive} turns the asking on; alone, it waits as long as the system's default, two hours on Linux.
 * Public with a no-argument constructor: pgjdbc makes it from its name.
 */
public final class KeepAliveSocketFactory extends SocketFactory {

  @Override
  public Socket createSocket() throws IOException {
    Socket socket = new Socket();
    set(socket, ExtendedSocketOptions.TCP_KEEPIDLE, 60);
    set(socket, ExtendedSocketOptions.TCP_KEEPINTERVAL, 15);
    set(socket, ExtendedSocketOptions.TCP_KEEPCOUNT, 4);
    return socket;
  }

  private static void set(Socket socket, SocketOption<Integer> option, int value) throws IOException {
    if (socket.supportedOptions().contains(option)) socket.setOption(option, value);
  }

  // The connected forms, which pgjdbc does not call: it connects the socket itself, under its connect timeout.

  @Override
  public Socket createSocket(String host, int port) throws IOException {
    return new Socket(host, port);
  }

  @Override
  public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
    return new Socket(host, port, localHost, localPort);
  }

  @Override
  public Socket createSocket(InetAddress host, int port) throws IOException {
    return new Socket(host, port);
  }

  @Override
  public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
    return new Socket(address, port, localAddress, localPort);
  }
}

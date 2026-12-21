package top.lsfstudio.quic.transport;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Test-only controllable UDP relay / fault injector used by the Phase 4D lifecycle tests.
 *
 * <p>One instance relays between a single client and one fixed server endpoint. It uses ONE
 * bound DatagramSocket for both directions: datagrams whose source is the configured server
 * endpoint are server-to-client replies; every other source is treated as the (single) client
 * and remembered as the reply destination. This is sufficient for a deterministic
 * loopback blackhole / packet-loss simulation and keeps the relay itself dependency-free.</p>
 *
 * <p>Fault injection is deliberately simple and race-free: while {@link #blackhole()} is
 * active every received datagram is counted and dropped, in both directions. Restoring the
 * relay does NOT replay dropped data; QUIC is responsible for retransmitting what it still
 * needs. This is what makes the transient-outage test meaningful.</p>
 */
final class UdpRelayProxy implements AutoCloseable {
    private static final InetAddress LOOPBACK_V4;

    static {
        try {
            LOOPBACK_V4 = InetAddress.getByName("127.0.0.1");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final DatagramSocket socket;
    private final InetSocketAddress server;
    private final Thread forwarder;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean blockClientToServer = new AtomicBoolean(false);
    private final AtomicBoolean blockServerToClient = new AtomicBoolean(false);
    private final AtomicLong forwardedToServer = new AtomicLong();
    private final AtomicLong forwardedToClient = new AtomicLong();
    private final AtomicLong droppedToServer = new AtomicLong();
    private final AtomicLong droppedToClient = new AtomicLong();
    private volatile InetSocketAddress clientAddress;

    UdpRelayProxy(int serverPort) throws SocketException {
        if (serverPort < 1 || serverPort > 65535) {
            throw new IllegalArgumentException("serverPort out of range: " + serverPort);
        }
        this.server = new InetSocketAddress(LOOPBACK_V4, serverPort);
        this.socket = new DatagramSocket(0, LOOPBACK_V4);
        this.socket.setSoTimeout(100);
        this.forwarder = Thread.ofPlatform().daemon().name("p4d-udp-relay-" + port()).unstarted(this::forwardLoop);
        this.forwarder.start();
    }

    int port() {
        return socket.getLocalPort();
    }

    int serverPort() {
        return server.getPort();
    }

    /** Drops every datagram in both directions until {@link #restore()}. */
    void blackhole() {
        blockClientToServer.set(true);
        blockServerToClient.set(true);
    }

    void restore() {
        blockClientToServer.set(false);
        blockServerToClient.set(false);
    }

    /** One-way loss window: keeps client-to-server traffic flowing but drops every reply. */
    void dropServerToClient(boolean drop) {
        blockServerToClient.set(drop);
    }

    long forwardedToServer() {
        return forwardedToServer.get();
    }

    long forwardedToClient() {
        return forwardedToClient.get();
    }

    long droppedToServer() {
        return droppedToServer.get();
    }

    long droppedToClient() {
        return droppedToClient.get();
    }

    long totalDropped() {
        return droppedToServer.get() + droppedToClient.get();
    }

    private void forwardLoop() {
        byte[] buffer = new byte[65_535];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        while (!closed.get()) {
            packet.setLength(buffer.length);
            try {
                socket.receive(packet);
            } catch (SocketTimeoutException idle) {
                continue;
            } catch (IOException receiveFailed) {
                if (closed.get()) {
                    return;
                }
                continue;
            }
            InetSocketAddress source = (InetSocketAddress) packet.getSocketAddress();
            int length = packet.getLength();
            try {
                if (source.getPort() == server.getPort() && source.getAddress().equals(server.getAddress())) {
                    InetSocketAddress target = clientAddress;
                    if (target == null) {
                        continue;
                    }
                    if (blockServerToClient.get()) {
                        droppedToClient.incrementAndGet();
                        continue;
                    }
                    socket.send(new DatagramPacket(buffer, length, target));
                    forwardedToClient.incrementAndGet();
                } else {
                    // A new source port means a new QUIC connection; replies go to the newest client.
                    clientAddress = source;
                    if (blockClientToServer.get()) {
                        droppedToServer.incrementAndGet();
                        continue;
                    }
                    socket.send(new DatagramPacket(buffer, length, server));
                    forwardedToServer.incrementAndGet();
                }
            } catch (IOException sendFailed) {
                if (closed.get()) {
                    return;
                }
                // A transient loopback send failure only loses that datagram, like real UDP.
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        socket.close();
        try {
            forwarder.join(2_000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public String toString() {
        return "UdpRelayProxy[port=" + port() + ", serverPort=" + serverPort()
                + ", fwdToServer=" + forwardedToServer.get() + ", fwdToClient=" + forwardedToClient.get()
                + ", dropToServer=" + droppedToServer.get() + ", dropToClient=" + droppedToClient.get() + ']';
    }
}

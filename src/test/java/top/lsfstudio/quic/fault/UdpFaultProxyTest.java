package top.lsfstudio.quic.fault;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Self-tests for {@link UdpFaultProxy} using plain Java UDP sockets (no QUIC).
 * They pin down the injector's own behaviour: pass-through, one-way delay/jitter,
 * deterministic per-direction loss, full blocking + recovery, intermittent clock
 * blocking, and the lossy token-bucket byte-rate cap.
 */
class UdpFaultProxyTest {
    private static final InetAddress LOOPBACK = loopback();

    private static InetAddress loopback() {
        try {
            return InetAddress.getByName("127.0.0.1");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @Test
    @Timeout(15)
    void passThroughForwardsBothWaysAndCountsDatagrams() throws Exception {
        try (EchoServer server = new EchoServer(true);
             UdpFaultProxy proxy = new UdpFaultProxy(server.port());
             DatagramSocket client = newClient()) {
            for (int i = 0; i < 3; i++) {
                byte[] payload = ("pass-through-" + i).getBytes();
                assertArrayEquals(payload, exchange(client, proxy.port(), payload, 2000));
            }
            assertEquals(3, server.received.get());
            UdpFaultProxy.Stats stats = proxy.stats();
            assertEquals(3, stats.clientDatagramsReceived());
            assertEquals(3, stats.clientDatagramsForwarded());
            assertEquals(0, stats.clientDatagramsDropped());
            assertEquals(3, stats.serverDatagramsReceived());
            assertEquals(3, stats.serverDatagramsForwarded());
            assertEquals(0, stats.serverDatagramsDropped());
            assertEquals(0, stats.totalDropped());
            assertEquals(0, stats.delayedDatagrams());
            assertTrue(stats.bytesForwarded() >= 6 * "pass-through-0".length());
            assertEquals(0, stats.sendFailures());
        }
    }

    @Test
    @Timeout(20)
    void delayAndJitterApplyInBothDirectionsWithoutBreakingEcho() throws Exception {
        try (EchoServer server = new EchoServer(true);
             UdpFaultProxy proxy = new UdpFaultProxy(server.port());
             DatagramSocket client = newClient()) {
            proxy.setDelayMillis(70).setJitterMillis(30);
            byte[] payload = "delayed-echo".getBytes();
            long started = System.nanoTime();
            byte[] echoed = exchange(client, proxy.port(), payload, 3000);
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000L;
            assertArrayEquals(payload, echoed);
            // 70 ms each way is the floor; allow scheduler slack below that floor only.
            assertTrue(elapsedMillis >= 120, "round trip should include both one-way delays, elapsed=" + elapsedMillis);
            UdpFaultProxy.Stats stats = proxy.stats();
            assertTrue(stats.delayedDatagrams() >= 2, "both request and reply must take the delayed path");
            assertEquals(1, stats.clientDatagramsForwarded());
            assertEquals(1, stats.serverDatagramsForwarded());
            assertEquals(0, stats.totalDropped());
        }
    }

    @Test
    @Timeout(20)
    void dropEveryNthIsDeterministicPerDirection() throws Exception {
        try (EchoServer server = new EchoServer(true);
             UdpFaultProxy proxy = new UdpFaultProxy(server.port());
             DatagramSocket client = newClient()) {
            proxy.setDropEveryNth(2);
            for (int i = 0; i < 4; i++) {
                client.send(new DatagramPacket(new byte[]{(byte) i}, 1, new InetSocketAddress(LOOPBACK, proxy.port())));
                Thread.sleep(40);
            }
            await("all four client datagrams classified", 3000, () -> {
                UdpFaultProxy.Stats s = proxy.stats();
                return s.clientDatagramsReceived() == 4
                        && s.clientDatagramsForwarded() == 2
                        && s.clientDatagramsDropped() == 2
                        && s.serverDatagramsReceived() == 2
                        && s.serverDatagramsForwarded() + s.serverDatagramsDropped() == 2;
            });
            // Client -> server: #2 and #4 dropped. Server echoes the two it received;
            // server -> client: its #2 reply is dropped, so exactly one echo arrives.
            client.setSoTimeout(400);
            List<byte[]> echoes = new ArrayList<>();
            byte[] buffer = new byte[1024];
            while (true) {
                DatagramPacket reply = new DatagramPacket(buffer, buffer.length);
                try {
                    client.receive(reply);
                } catch (SocketTimeoutException end) {
                    break;
                }
                echoes.add(Arrays.copyOf(reply.getData(), reply.getLength()));
            }
            assertEquals(1, echoes.size(), "exactly one of the two replies must pass the server->client loss rule");
            assertArrayEquals(new byte[]{0}, echoes.get(0));
            UdpFaultProxy.Stats stats = proxy.stats();
            assertEquals(4, stats.clientDatagramsReceived());
            assertEquals(2, stats.clientDatagramsForwarded());
            assertEquals(2, stats.clientDatagramsDropped());
            assertEquals(2, stats.serverDatagramsReceived());
            assertEquals(1, stats.serverDatagramsForwarded());
            assertEquals(1, stats.serverDatagramsDropped());
            assertEquals(3, stats.lossDrops());
            assertEquals(0, stats.blockedDrops());
            assertEquals(2, server.received.get());
        }
    }

    @Test
    @Timeout(20)
    void blockDropsAllDatagramsUntilRecover() throws Exception {
        try (EchoServer server = new EchoServer(true);
             UdpFaultProxy proxy = new UdpFaultProxy(server.port());
             DatagramSocket client = newClient()) {
            assertArrayEquals("before-block".getBytes(), exchange(client, proxy.port(), "before-block".getBytes(), 2000));
            proxy.block();
            assertTrue(proxy.isBlocking());
            assertNull(exchange(client, proxy.port(), "blocked-1".getBytes(), 250));
            assertNull(exchange(client, proxy.port(), "blocked-2".getBytes(), 250));
            UdpFaultProxy.Stats blocked = proxy.stats();
            assertEquals(3, blocked.clientDatagramsReceived());
            assertEquals(1, blocked.clientDatagramsForwarded());
            assertEquals(2, blocked.clientDatagramsDropped());
            assertEquals(2, blocked.blockedDrops());
            assertEquals(1, blocked.serverDatagramsReceived(), "blocked client datagrams must never reach the server");
            assertEquals(1, server.received.get());

            proxy.recover();
            assertArrayEquals("after-recover".getBytes(), exchange(client, proxy.port(), "after-recover".getBytes(), 2000));
            UdpFaultProxy.Stats recovered = proxy.stats();
            assertEquals(4, recovered.clientDatagramsReceived());
            assertEquals(2, recovered.clientDatagramsForwarded());
            assertEquals(2, recovered.blockedDrops());
            assertEquals(2, recovered.serverDatagramsReceived());
            assertEquals(2, server.received.get());
        }
    }

    @Test
    @Timeout(25)
    void intermittentBlockingAlternatesOnAClockAndRecoveryRestoresPassThrough() throws Exception {
        try (EchoServer server = new EchoServer(true);
             UdpFaultProxy proxy = new UdpFaultProxy(server.port());
             DatagramSocket client = newClient()) {
            proxy.setIntermittent(400, 240); // 240 ms blocked, 160 ms open per 400 ms period
            long deadline = System.nanoTime() + 1_400_000_000L;
            int attempts = 0;
            while (System.nanoTime() < deadline) {
                exchange(client, proxy.port(), ("intermittent-" + attempts).getBytes(), 60);
                attempts++;
                Thread.sleep(20);
            }
            assertTrue(attempts >= 5, "precondition: several attempts must have been made, attempts=" + attempts);
            int attempted = attempts;
            await("intermittent traffic classified", 3000, () -> proxy.stats().clientDatagramsReceived() >= attempted);
            UdpFaultProxy.Stats stats = proxy.stats();
            assertTrue(stats.blockedDrops() > 0, "blocked windows must drop traffic");
            assertTrue(stats.clientDatagramsForwarded() > 0, "open windows must still forward traffic");
            assertTrue(stats.serverDatagramsReceived() > 0, "server must have received some open-window datagrams");
            assertTrue(stats.clientDatagramsForwarded() < stats.clientDatagramsReceived(),
                    "not every datagram should be forwarded in a partially blocked clock");

            proxy.clearIntermittent();
            // Drain any reply that was forwarded just before the switch.
            client.setSoTimeout(100);
            try {
                client.receive(new DatagramPacket(new byte[1024], 1024));
            } catch (SocketTimeoutException expected) {
                // Nothing left in flight.
            }
            long blockedBefore = proxy.stats().blockedDrops();
            byte[] after = "after-intermittent".getBytes();
            assertArrayEquals(after, exchange(client, proxy.port(), after, 2000));
            assertEquals(blockedBefore, proxy.stats().blockedDrops(),
                    "after clearIntermittent no further datagram may be blocked");
        }
    }

    @Test
    @Timeout(20)
    void bandwidthLimitDropsExcessBurstThenAllowsTrafficAfterRefill() throws Exception {
        try (EchoServer server = new EchoServer(false);
             UdpFaultProxy proxy = new UdpFaultProxy(server.port());
             DatagramSocket client = newClient()) {
            proxy.setBandwidthLimit(8_000, 1_600);
            byte[] payload = new byte[1_000];
            for (int i = 0; i < 6; i++) {
                client.send(new DatagramPacket(payload, payload.length, new InetSocketAddress(LOOPBACK, proxy.port())));
            }
            await("client burst classified", 3000, () -> {
                UdpFaultProxy.Stats s = proxy.stats();
                return s.clientDatagramsReceived() == 6 && s.clientDatagramsForwarded() + s.clientDatagramsDropped() == 6;
            });
            await("forwarded burst reached server", 3000,
                    () -> server.received.get() == proxy.stats().clientDatagramsForwarded());
            UdpFaultProxy.Stats burst = proxy.stats();
            assertTrue(burst.throttleDrops() >= 1,
                    "a tight 6 x 1000 byte burst against an 8000 B/s, 1600-byte bucket must drop excess datagrams");
            assertTrue(burst.clientDatagramsForwarded() >= 1, "the first datagram must still get through");
            assertTrue(burst.clientDatagramsForwarded() < 6, "not all six datagrams should fit in the burst budget");
            assertEquals(0, burst.lossDrops());
            assertEquals(0, burst.blockedDrops());
            assertEquals(burst.clientDatagramsForwarded(), server.received.get());

            int before = server.received.get();
            Thread.sleep(350); // 8 B/ms * 350 ms = 2800 tokens; bucket capped at 1600 -> one more 1000-byte datagram fits
            client.send(new DatagramPacket(payload, payload.length, new InetSocketAddress(LOOPBACK, proxy.port())));
            await("single datagram after token refill reaches server", 2000, () -> server.received.get() == before + 1);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static DatagramSocket newClient() throws IOException {
        DatagramSocket socket = new DatagramSocket(new InetSocketAddress(LOOPBACK, 0));
        socket.setSoTimeout(2000);
        return socket;
    }

    /** Sends one datagram and returns the echoed bytes, or null after the receive timeout. */
    private static byte[] exchange(DatagramSocket client, int proxyPort, byte[] payload, int timeoutMillis) throws IOException {
        client.setSoTimeout(timeoutMillis);
        client.send(new DatagramPacket(payload, payload.length, new InetSocketAddress(LOOPBACK, proxyPort)));
        byte[] buffer = new byte[65_535];
        DatagramPacket reply = new DatagramPacket(buffer, buffer.length);
        try {
            client.receive(reply);
        } catch (SocketTimeoutException timeout) {
            return null;
        }
        return Arrays.copyOf(reply.getData(), reply.getLength());
    }

    private static void await(String description, long timeoutMillis, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        fail("Timed out waiting for: " + description);
    }

    /** Minimal loopback UDP echo/counting server independent of Kwik. */
    private static final class EchoServer implements AutoCloseable {
        final DatagramSocket socket;
        final AtomicInteger received = new AtomicInteger();
        final Thread thread;

        EchoServer(boolean echo) throws IOException {
            socket = new DatagramSocket(new InetSocketAddress(LOOPBACK, 0));
            thread = new Thread(() -> {
                byte[] buffer = new byte[65_535];
                while (!socket.isClosed()) {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    try {
                        socket.receive(packet);
                    } catch (IOException e) {
                        break;
                    }
                    received.incrementAndGet();
                    if (echo) {
                        try {
                            socket.send(new DatagramPacket(packet.getData(), packet.getLength(), packet.getSocketAddress()));
                        } catch (IOException ignored) {
                            break;
                        }
                    }
                }
            }, "udp-fault-proxy-test-echo");
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        @Override
        public void close() {
            socket.close();
            try {
                thread.join(2000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}

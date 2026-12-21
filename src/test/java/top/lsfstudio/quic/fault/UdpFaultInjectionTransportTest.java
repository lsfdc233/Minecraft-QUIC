package top.lsfstudio.quic.fault;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tech.kwik.core.ConnectionListener;
import tech.kwik.core.ConnectionTerminatedEvent;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import top.lsfstudio.quic.connection.QuicConnectionNegotiator;
import top.lsfstudio.quic.connection.TransportMode;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;
import top.lsfstudio.quic.stream.FrameStreams;
import top.lsfstudio.quic.stream.LsfServerStreamGroup;
import top.lsfstudio.quic.transport.CertificatePin;
import top.lsfstudio.quic.transport.QuicClientSession;
import top.lsfstudio.quic.transport.QuicServerTransport;
import top.lsfstudio.quic.transport.QuicTls;
import top.lsfstudio.quic.transport.QuicTransportException;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real Kwik QUIC handshakes and Frame traffic over loopback UDP that is routed through
 * {@link UdpFaultProxy}. This is a loopback, user-space datagram fault injector: it is
 * NOT tc netem, a WAN, NAT, MTU or network-switch test. All runs use the real pin and
 * ALPN handshake; no insecure option is used.
 *
 * <p>Covered faults: fixed delay, deterministic sparse loss, UDP blackhole during a
 * handshake (fallback-allowed timeout), UDP blackhole during an established session
 * (session closes on idle timeout and a new connection succeeds after recovery), and a
 * short block shorter than the idle timeout (existing connection resumes). A delayed
 * five-stream Phase 2D handshake is also exercised.</p>
 */
class UdpFaultInjectionTransportTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;
    private static final InetAddress LOOPBACK = loopback();
    private static final String LOGICAL_HOST = "compat.example.test";
    private static final int LOGICAL_PORT = 25565;

    private static QuicTls.KeyMaterial identity;

    @BeforeAll
    static void generateIdentity() throws Exception {
        identity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(7));
    }

    private static InetAddress loopback() {
        try {
            return InetAddress.getByName("127.0.0.1");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @Test
    @Timeout(45)
    void delayedUdpCompletesPacketV2NegotiationAndFrameEcho() throws Exception {
        try (PacketServer server = startPacketServer(Duration.ofSeconds(5), Duration.ofSeconds(20));
             UdpFaultProxy proxy = new UdpFaultProxy(server.port())) {
            proxy.setDelayMillis(40);
            long started = System.nanoTime();
            QuicConnectionNegotiator.Negotiated negotiated = negotiatePacket(proxy.port(),
                    Duration.ofSeconds(6), Duration.ofSeconds(20), identity.pin());
            try (negotiated) {
                FrameInputStream input = new FrameInputStream(negotiated.session().stream().getInputStream(), LIMITS);
                byte[] payload = new byte[2048];
                new Random(0x4F4C).nextBytes(payload);
                Frame echoed = roundTrip(negotiated, input, 1L, payload);
                assertEquals(1L, echoed.sequence());
                assertArrayEquals(payload, echoed.payload());
                assertEquals(TransportMode.QUIC_PACKET_V2, negotiated.context().mode());
                assertTrue(negotiated.session().isOpen());
                long elapsedMillis = (System.nanoTime() - started) / 1_000_000L;
                // Loose lower bound: the delayed-datagram counter below is the primary evidence.
                // A 40 ms one-way delay makes even a minimal handshake + echo take well over 100 ms.
                assertTrue(elapsedMillis >= 100,
                        "a 40 ms one-way delay across handshake + echo must be observable, elapsed=" + elapsedMillis);
                UdpFaultProxy.Stats stats = proxy.stats();
                System.out.println("[4f-fault] delayed run: elapsed=" + elapsedMillis
                        + " ms; delayedDatagrams=" + stats.delayedDatagrams());
                assertTrue(stats.delayedDatagrams() >= 6,
                        "handshake and echo datagrams must have taken the delayed path, delayed=" + stats.delayedDatagrams());
                assertEquals(0, stats.totalDropped());
                assertEquals(0, stats.sendFailures());
                assertEquals(1, server.v2HandlerCalls.get());
            }
        }
    }

    @Test
    @Timeout(90)
    void sparseDeterministicPacketLossIsRetransmittedByQuic() throws Exception {
        try (PacketServer server = startPacketServer(Duration.ofSeconds(5), Duration.ofSeconds(20));
             UdpFaultProxy proxy = new UdpFaultProxy(server.port())) {
            QuicConnectionNegotiator.Negotiated negotiated = negotiatePacket(proxy.port(),
                    Duration.ofSeconds(8), Duration.ofSeconds(20), identity.pin());
            try (negotiated) {
                FrameInputStream input = new FrameInputStream(negotiated.session().stream().getInputStream(), LIMITS);
                // Establish over a clear path first, then enable loss for a payload large enough
                // to guarantee several deterministic drops in both directions. (Starting loss on
                // the handshake with only ~15 datagrams could drop one packet and prove little.)
                byte[] warmup = "warmup-before-loss".getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(warmup, roundTrip(negotiated, input, 1L, warmup).payload());

                proxy.setDropEveryNth(5); // drop every 5th datagram, counted separately per direction
                byte[] payload = new byte[32 * 1024];
                new Random(0x1055).nextBytes(payload);
                Frame echoed = roundTrip(negotiated, input, 2L, payload);
                assertArrayEquals(payload, echoed.payload(), "QUIC must retransmit the lost stream bytes, not truncate/duplicate them");
                assertTrue(negotiated.session().isOpen(), "a lossy but working path must not tear down the session");

                // Wait for the proxy to finish accounting the deterministic drops (the echo can
                // complete while the last dropped datagram's counter is still being updated).
                UdpFaultProxy.Stats stats = proxy.stats();
                long statsDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (stats.lossDrops() < 3 && System.nanoTime() < statsDeadline) {
                    Thread.sleep(20);
                    stats = proxy.stats();
                }
                assertTrue(stats.lossDrops() >= 3,
                        "the run must observe several real drops, not a single borderline packet: " + stats);
                assertTrue(stats.clientDatagramsForwarded() > 0 && stats.serverDatagramsForwarded() > 0);
                assertEquals(0, stats.sendFailures());
                System.out.println("[4f-fault] loss run: dropped=" + stats.lossDrops()
                        + " c2s=" + stats.clientDatagramsForwarded() + "/" + stats.clientDatagramsReceived()
                        + " s2c=" + stats.serverDatagramsForwarded() + "/" + stats.serverDatagramsReceived());
            }
        }
    }

    @Test
    @Timeout(45)
    void blackholedHandshakeTimesOutAsFallbackAllowedAndRecoveryAllowsConnection() throws Exception {
        try (PacketServer server = startPacketServer(Duration.ofSeconds(5), Duration.ofSeconds(20));
             UdpFaultProxy proxy = new UdpFaultProxy(server.port())) {
            proxy.block();

            // Top of the selection chain: multi-stream (ALPN lsf-quic/3) is attempted first.
            long multiStarted = System.nanoTime();
            QuicTransportException multiFailure = assertThrows(QuicTransportException.class, () ->
                    QuicConnectionNegotiator.negotiateMultiStreamV2(LOGICAL_HOST, LOGICAL_PORT, "127.0.0.1", proxy.port(),
                            identity.pin(), Duration.ofMillis(500), Duration.ofSeconds(20), LIMITS));
            long multiElapsed = (System.nanoTime() - multiStarted) / 1_000_000L;
            assertAllowedFallbackFailure(multiFailure, "blackholed multi-stream handshake");
            assertTrue(multiElapsed >= 350, "must wait for the configured handshake timeout, elapsed=" + multiElapsed);

            // Next layer the bridge tries: packet-aware single stream (ALPN lsf-quic/2).
            long packetStarted = System.nanoTime();
            QuicTransportException packetFailure = assertThrows(QuicTransportException.class, () ->
                    QuicConnectionNegotiator.negotiatePacketV2(LOGICAL_HOST, LOGICAL_PORT, "127.0.0.1", proxy.port(),
                            identity.pin(), Duration.ofMillis(500), Duration.ofSeconds(20), LIMITS));
            long packetElapsed = (System.nanoTime() - packetStarted) / 1_000_000L;
            assertAllowedFallbackFailure(packetFailure, "blackholed packet-v2 handshake");
            assertTrue(packetElapsed >= 350, "must wait for the configured handshake timeout, elapsed=" + packetElapsed);

            assertEquals(0, server.v2HandlerCalls.get(), "no QUIC stream may reach the server while UDP is blackholed");
            assertEquals(0, server.v1HandlerCalls.get());
            assertTrue(proxy.stats().blockedDrops() > 0, "client handshake datagrams must have been dropped by the blocked proxy");
            assertTrue(server.alive(), "the server itself must remain healthy while a client cannot reach it");

            proxy.recover();
            QuicConnectionNegotiator.Negotiated negotiated = negotiatePacket(proxy.port(),
                    Duration.ofSeconds(6), Duration.ofSeconds(20), identity.pin());
            try (negotiated) {
                FrameInputStream input = new FrameInputStream(negotiated.session().stream().getInputStream(), LIMITS);
                byte[] payload = "after-udp-recovery".getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(payload, roundTrip(negotiated, input, 1L, payload).payload());
                assertEquals(1, server.v2HandlerCalls.get(), "the recovered path must reach the same server over a new QUIC connection");
            }
        }
    }

    @Test
    @Timeout(60)
    void blackholedEstablishedSessionClosesOnIdleTimeoutAndNewConnectionWorksAfterRecovery() throws Exception {
        Duration idle = Duration.ofMillis(2500);
        try (PacketServer server = startPacketServer(Duration.ofSeconds(5), idle);
             UdpFaultProxy proxy = new UdpFaultProxy(server.port())) {
            QuicConnectionNegotiator.Negotiated first = negotiatePacket(proxy.port(),
                    Duration.ofSeconds(5), idle, identity.pin());
            TerminationWatch watch = new TerminationWatch();
            first.session().connection().setConnectionListener(watch);
            ExecutorService reader = Executors.newSingleThreadExecutor(daemon("4f-blackhole-reader"));
            try (first) {
                FrameInputStream input = new FrameInputStream(first.session().stream().getInputStream(), LIMITS);
                byte[] before = "before-blackhole".getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(before, roundTrip(first, input, 1L, before).payload());
                assertTrue(first.session().isOpen());

                proxy.block();
                long outageStarted = System.nanoTime();
                Future<Frame> pending = reader.submit(() ->
                        roundTrip(first, input, 2L, "must-not-arrive-during-blackhole".getBytes(StandardCharsets.UTF_8)));
                assertThrows(TimeoutException.class, () -> pending.get(500, TimeUnit.MILLISECONDS),
                        "no stream frame may complete while all UDP datagrams are dropped");
                pending.cancel(true);
                assertTrue(proxy.stats().blockedDrops() > 0,
                        "the blocked proxy must actually have dropped client datagrams during the outage");

                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (first.session().isOpen() && System.nanoTime() < deadline) {
                    Thread.sleep(25);
                }
                long closeElapsedMillis = Duration.ofNanos(System.nanoTime() - outageStarted).toMillis();
                assertFalse(first.session().isOpen(),
                        "an established QUIC session must close on its idle timeout after a persistent UDP blackhole");
                assertTrue(watch.latch.await(5, TimeUnit.SECONDS),
                        "the client connection listener must observe the blackhole termination");
                assertEquals(1, watch.count.get(), "the termination event must be delivered exactly once");
                assertTrue(watch.event.closeReason() == ConnectionTerminatedEvent.CloseReason.IdleTimeout
                                || watch.event.closeReason() == ConnectionTerminatedEvent.CloseReason.ConnectionLost,
                        "blackhole termination must be IdleTimeout or ConnectionLost, got " + watch.event.closeReason());
                assertTrue(closeElapsedMillis >= idle.toMillis(),
                        "the session must not close before the negotiated idle timeout lower bound; elapsed="
                                + closeElapsedMillis + " ms, idle=" + idle.toMillis() + " ms");
                System.out.println("[4f-fault] established blackhole closed in " + closeElapsedMillis
                        + " ms; reason=" + watch.event.closeReason()
                        + "; blockedDrops=" + proxy.stats().blockedDrops());
                assertTrue(server.alive(), "losing one client to a UDP blackhole must not kill the server");
            } finally {
                reader.shutdownNow();
            }

            proxy.recover();
            QuicConnectionNegotiator.Negotiated second = negotiatePacket(proxy.port(),
                    Duration.ofSeconds(6), Duration.ofSeconds(20), identity.pin());
            try (second) {
                FrameInputStream input = new FrameInputStream(second.session().stream().getInputStream(), LIMITS);
                byte[] after = "new-connection-after-recovery".getBytes(StandardCharsets.UTF_8);
                Frame echoed = roundTrip(second, input, 1L, after);
                assertArrayEquals(after, echoed.payload());
                assertTrue(second.session().isOpen());
                assertEquals(2, server.v2HandlerCalls.get(), "recovery requires a new QUIC connection; the server accepted it");
            }
        }
    }

    @Test
    @Timeout(60)
    void shortBlackholeBelowIdleTimeoutResumesTheExistingConnectionAfterRecovery() throws Exception {
        try (PacketServer server = startPacketServer(Duration.ofSeconds(5), Duration.ofSeconds(20));
             UdpFaultProxy proxy = new UdpFaultProxy(server.port())) {
            QuicConnectionNegotiator.Negotiated negotiated = negotiatePacket(proxy.port(),
                    Duration.ofSeconds(5), Duration.ofSeconds(20), identity.pin());
            ExecutorService reader = Executors.newSingleThreadExecutor(daemon("4f-resume-reader"));
            try (negotiated) {
                FrameInputStream input = new FrameInputStream(negotiated.session().stream().getInputStream(), LIMITS);
                byte[] before = "before-short-outage".getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(before, roundTrip(negotiated, input, 1L, before).payload());

                proxy.block();
                byte[] during = "sent-during-short-outage".getBytes(StandardCharsets.UTF_8);
                Future<Frame> pending = reader.submit(() -> roundTrip(negotiated, input, 2L, during));
                Thread.sleep(500);
                assertFalse(pending.isDone(), "the echo cannot complete while UDP is fully blocked");
                assertTrue(negotiated.session().isOpen(), "a 500 ms outage is far below the 20 s idle timeout");
                assertTrue(proxy.stats().blockedDrops() > 0);

                proxy.recover();
                Frame resumed = pending.get(12, TimeUnit.SECONDS);
                assertArrayEquals(during, resumed.payload(),
                        "the retransmitted in-flight frame must arrive after UDP recovery");
                assertTrue(negotiated.session().isOpen(), "the existing QUIC connection must survive a short outage");
                byte[] after = "after-short-outage".getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(after, roundTrip(negotiated, input, 3L, after).payload());
                assertEquals(1, server.v2HandlerCalls.get(), "no new QUIC stream was needed to resume");
            } finally {
                reader.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(75)
    void delayedFiveStreamPhase2DHandshakeAndBulkFrameStillWorkThroughTheProxy() throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool(daemon("4f-multistream-server"));
        Map<QuicConnection, LsfServerStreamGroup> groups = new ConcurrentHashMap<>();
        QuicServerTransport transport = null;
        UdpFaultProxy proxy = null;
        QuicConnectionNegotiator.NegotiatedMulti multi = null;
        try {
            transport = QuicServerTransport.builder()
                    .port(0)
                    .bindAddress(LOOPBACK)
                    .alpn(QuicProtocol.ALPN)
                    .keyMaterial(identity)
                    .executor(executor)
                    .streamHandler(stream -> { })
                    .additionalProtocol(QuicProtocol.ALPN_MULTI_STREAM_V2, new QuicServerTransport.ConnectionStreamHandler() {
                        @Override
                        public void accept(QuicConnection connection, QuicStream stream) {
                            groups.computeIfAbsent(connection, owner -> new LsfServerStreamGroup(owner, LIMITS))
                                    .acceptStream(stream);
                        }
                    })
                    .maxBidirectionalStreams(8)
                    .maxTotalBidirectionalStreams(8)
                    .handshakeTimeout(Duration.ofSeconds(5))
                    .idleTimeout(Duration.ofSeconds(20))
                    .start();
            proxy = new UdpFaultProxy(transport.port());
            proxy.setDelayMillis(25);
            multi = QuicConnectionNegotiator.negotiateMultiStreamV2(LOGICAL_HOST, LOGICAL_PORT, "127.0.0.1", proxy.port(),
                    identity.pin(), Duration.ofSeconds(7), Duration.ofSeconds(20), LIMITS);
            assertTrue(multi.session().isOpen());
            assertEquals(TransportMode.QUIC_MULTISTREAM_V2, multi.context().mode());
            assertEquals(5, multi.session().streamIds().size(), "five logical streams must finish StreamInit through delay");
            LsfServerStreamGroup group = groups.values().stream().findFirst()
                    .orElseThrow(() -> new AssertionError("server never created a multi-stream group"));
            assertTrue(group.awaitReady(Duration.ofSeconds(8)), "server group must become READY under 25 ms one-way delay");

            byte[] payload = new byte[4096];
            new Random(0x2D).nextBytes(payload);
            Frame bulk = multi.session().router().newOutboundPacketFrame(StreamType.BULK, 0x27, payload);
            multi.session().writeFrame(bulk);
            Frame received = group.input(StreamType.BULK).readRequired();
            assertEquals(bulk, received);

            Frame reply = group.router().newOutboundPacketFrame(StreamType.BULK, 0x28, payload);
            FrameStreams.writeFrameAndFlush(group.stream(StreamType.BULK).getOutputStream(), reply, LIMITS);
            Frame receivedReply = multi.session().input(StreamType.BULK).readRequired();
            assertArrayEquals(payload, receivedReply.payload());
            assertEquals(StreamType.BULK, receivedReply.streamType());
            assertEquals(2L, receivedReply.sequence());

            UdpFaultProxy.Stats stats = proxy.stats();
            assertTrue(stats.delayedDatagrams() >= 20,
                    "five StreamInit exchanges plus data must have taken the delayed path, delayed=" + stats.delayedDatagrams());
            assertEquals(0, stats.totalDropped());
            group.close();
        } finally {
            if (multi != null) {
                multi.close();
            }
            for (LsfServerStreamGroup group : groups.values()) {
                group.close();
            }
            if (transport != null) {
                transport.close();
            }
            if (proxy != null) {
                proxy.close();
            }
            executor.shutdownNow();
        }
    }

    @Test
    @Timeout(45)
    void wrongPinThroughFaultProxyIsAlwaysASecurityFailureAndNeverFallbackAllowed() throws Exception {
        try (PacketServer server = startPacketServer(Duration.ofSeconds(5), Duration.ofSeconds(20));
             UdpFaultProxy proxy = new UdpFaultProxy(server.port())) {
            proxy.setDelayMillis(15);
            CertificatePin wrongPin = CertificatePin.ofHex("00".repeat(32));
            QuicTransportException failure = assertThrows(QuicTransportException.class, () ->
                    negotiatePacket(proxy.port(), Duration.ofSeconds(4), Duration.ofSeconds(15), wrongPin));
            assertTrue(failure instanceof top.lsfstudio.quic.transport.QuicSecurityException, "wrong pin must remain a security exception");
            assertFalse(failure.fallbackAllowed(), "pin mismatch must never allow TCP fallback");
            assertTrue(failure.isSecurityFailure());
            assertEquals(top.lsfstudio.quic.transport.TransportFailureKind.PIN_MISMATCH, failure.failureKind());
            assertEquals(0, server.v2HandlerCalls.get(), "no stream may reach the handler after a pin mismatch");
            assertTrue(proxy.stats().clientDatagramsForwarded() > 0, "the failed handshake still traversed real proxied UDP");

            QuicConnectionNegotiator.Negotiated good = negotiatePacket(proxy.port(),
                    Duration.ofSeconds(5), Duration.ofSeconds(20), identity.pin());
            try (good) {
                FrameInputStream input = new FrameInputStream(good.session().stream().getInputStream(), LIMITS);
                assertArrayEquals("good-pin".getBytes(StandardCharsets.UTF_8),
                        roundTrip(good, input, 1L, "good-pin".getBytes(StandardCharsets.UTF_8)).payload());
                assertEquals(1, server.v2HandlerCalls.get());
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private static void assertAllowedFallbackFailure(QuicTransportException failure, String context) {
        System.out.println("[4f-fault] " + context + ": " + failure.getClass().getSimpleName()
                + " kind=" + failure.failureKind() + " message=" + failure.getMessage());
        assertEquals(QuicTransportException.Category.UNAVAILABLE, failure.category(),
                context + " must be an ordinary availability failure");
        assertTrue(failure.fallbackAllowed(), context + " must be allowed to fall back to TCP");
        assertFalse(failure.isSecurityFailure(), context + " must not be a security failure");
        assertTrue(failure.failureKind() == top.lsfstudio.quic.transport.TransportFailureKind.QUIC_TIMEOUT
                        || failure.failureKind() == top.lsfstudio.quic.transport.TransportFailureKind.NETWORK_UNAVAILABLE
                        || failure.failureKind() == top.lsfstudio.quic.transport.TransportFailureKind.NO_QUIC_LISTENER,
                context + " must stay in a broad availability kind, got " + failure.failureKind());
    }

    private static QuicConnectionNegotiator.Negotiated negotiatePacket(int proxyPort, Duration connectTimeout,
                                                                       Duration idleTimeout, CertificatePin pin)
            throws QuicTransportException {
        return QuicConnectionNegotiator.negotiatePacketV2(LOGICAL_HOST, LOGICAL_PORT, "127.0.0.1", proxyPort,
                pin, connectTimeout, idleTimeout, LIMITS);
    }

    private static Frame roundTrip(QuicConnectionNegotiator.Negotiated negotiated, FrameInputStream input,
                                   long sequence, byte[] payload) throws Exception {
        Frame frame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.CONTROL, 0,
                sequence, 0L, 0x01, payload);
        FrameStreams.writeFrameAndFlush(negotiated.session().stream().getOutputStream(), frame, LIMITS);
        Frame reply = input.readRequired();
        assertNotNull(reply);
        assertEquals(sequence, reply.sequence());
        return reply;
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    private static PacketServer startPacketServer(Duration handshakeTimeout, Duration idleTimeout) throws IOException {
        ExecutorService executor = Executors.newCachedThreadPool(daemon("4f-fault-packet-server"));
        AtomicInteger v1Calls = new AtomicInteger();
        AtomicInteger v2Calls = new AtomicInteger();
        try {
            QuicServerTransport transport = QuicServerTransport.builder()
                    .port(0)
                    .bindAddress(LOOPBACK)
                    .alpn(QuicProtocol.ALPN)
                    .keyMaterial(identity)
                    .executor(executor)
                    .streamHandler(stream -> {
                        v1Calls.incrementAndGet();
                        echoRaw(stream);
                    })
                    .additionalProtocol(QuicProtocol.ALPN_PACKET_V2, stream -> {
                        v2Calls.incrementAndGet();
                        echoFrames(stream);
                    })
                    .handshakeTimeout(handshakeTimeout)
                    .idleTimeout(idleTimeout)
                    .start();
            return new PacketServer(transport, executor, v1Calls, v2Calls);
        } catch (IOException | RuntimeException e) {
            executor.shutdownNow();
            throw e;
        }
    }

    private static void echoFrames(QuicStream stream) {
        try {
            FrameInputStream input = new FrameInputStream(stream.getInputStream(), LIMITS);
            OutputStream output = stream.getOutputStream();
            Frame frame;
            while ((frame = input.readFrame()) != null) {
                output.write(FrameCodec.encode(frame, LIMITS));
                output.flush();
            }
            output.close();
        } catch (IOException | RuntimeException peerClosedOrReset) {
            // The test assertions on the client side decide whether the exchange succeeded.
        }
    }

    private static void echoRaw(QuicStream stream) {
        try {
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = stream.getInputStream().read(buffer)) != -1) {
                stream.getOutputStream().write(buffer, 0, read);
                stream.getOutputStream().flush();
            }
            stream.getOutputStream().close();
        } catch (IOException | RuntimeException peerClosedOrReset) {
            // Ignored on the server side; the client side asserts the echo.
        }
    }

    /** Captures the Kwik client-side connection-terminated event (reason + exactly-once count). */
    private static final class TerminationWatch implements ConnectionListener {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicInteger count = new AtomicInteger();
        volatile ConnectionTerminatedEvent event;

        @Override
        public void disconnected(ConnectionTerminatedEvent event) {
            this.event = event;
            count.incrementAndGet();
            latch.countDown();
        }
    }

    private static final class PacketServer implements AutoCloseable {
        final QuicServerTransport transport;
        final ExecutorService executor;
        final AtomicInteger v1HandlerCalls;
        final AtomicInteger v2HandlerCalls;

        PacketServer(QuicServerTransport transport, ExecutorService executor,
                     AtomicInteger v1HandlerCalls, AtomicInteger v2HandlerCalls) {
            this.transport = transport;
            this.executor = executor;
            this.v1HandlerCalls = v1HandlerCalls;
            this.v2HandlerCalls = v2HandlerCalls;
        }

        int port() {
            return transport.port();
        }

        boolean alive() {
            return !transport.isClosed();
        }

        @Override
        public void close() {
            transport.close();
            executor.shutdownNow();
        }
    }
}

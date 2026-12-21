package top.lsfstudio.quic.connection;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tech.kwik.core.QuicStream;
import top.lsfstudio.quic.diagnostics.LsfConnectionSnapshot;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsManager;
import top.lsfstudio.quic.diagnostics.LsfRole;
import top.lsfstudio.quic.diagnostics.LsfTransportMetrics;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.transport.CertificatePin;
import top.lsfstudio.quic.transport.QuicSecurityException;
import top.lsfstudio.quic.transport.QuicServerTransport;
import top.lsfstudio.quic.transport.QuicTls;
import top.lsfstudio.quic.transport.QuicTransportException;

import java.net.InetAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real loopback tests for the pre-connect ALPN negotiation: the Packet-aware ALPN must
 * select the distinct v2 stream handler, pin failures must remain security failures,
 * and an ordinary ALPN mismatch must be reported as fallback-allowed.
 */
class QuicConnectionNegotiatorTest {
    private static QuicTls.KeyMaterial identity;

    @BeforeAll
    static void generateIdentity() throws Exception {
        identity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(7));
    }

    @Test
    @Timeout(40)
    void packetV2AlpnSelectsItsOwnHandlerAndReturnsAnActiveContext() throws Exception {
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger v2Calls = new AtomicInteger();
        CountDownLatch accepted = new CountDownLatch(1);
        try (ServerHandle server = startServer(stream -> primaryCalls.incrementAndGet(),
                stream -> { v2Calls.incrementAndGet(); accepted.countDown(); })) {
            QuicConnectionNegotiator.Negotiated negotiated = QuicConnectionNegotiator.negotiatePacketV2(
                    "play.example.test", 25565, "localhost", server.port(), identity.pin(),
                    Duration.ofSeconds(3), Duration.ofSeconds(10), ProtocolLimits.DEFAULT);
            try {
                LsfConnectionContext ctx = negotiated.context();
                assertEquals(TransportMode.QUIC_PACKET_V2, ctx.mode());
                assertTrue(ctx.isPacketAware());
                assertTrue(ctx.isActive());
                assertEquals("play.example.test", ctx.targetHost());
                assertEquals(25565, ctx.targetPort());
                assertEquals(ProtocolLimits.DEFAULT, ctx.limits());
                assertEquals(0, negotiated.session().streamId());
                // Kwik exposes a peer-initiated stream to the application only once its first STREAM data arrives.
                // In the real pipeline the first Frame is written after Login starts; trigger it explicitly here.
                negotiated.session().stream().getOutputStream().write(new byte[]{(byte) 0x4C, (byte) 0x53, 0x02});
                negotiated.session().stream().getOutputStream().close();
                assertTrue(accepted.await(3, TimeUnit.SECONDS), "v2 stream handler must be invoked");
                assertEquals(1, v2Calls.get());
                assertEquals(0, primaryCalls.get(), "the raw tunnel handler must not receive a v2 stream");

                ctx.close();
                assertTrue(ctx.isClosed());
                assertFalse(negotiated.session().isOpen(), "closing the context must close the QUIC session");
            } finally {
                negotiated.close();
            }
        }
    }

    @Test
    @Timeout(40)
    void relayManagedChannelInactiveClosesPipelineStateButKeepsSessionOpenUntilNegotiatedClose() throws Exception {
        try (ServerHandle server = startServer(stream -> { }, stream -> { })) {
            QuicConnectionNegotiator.Negotiated negotiated = QuicConnectionNegotiator.negotiatePacketV2(
                    "play.example.test", 25565, "localhost", server.port(), identity.pin(),
                    Duration.ofSeconds(3), Duration.ofSeconds(10), ProtocolLimits.DEFAULT);
            try {
                assertTrue(negotiated.session().isOpen());
                negotiated.context().onChannelInactive(); // what LsfFrameInboundHandler.channelInactive calls
                assertTrue(negotiated.context().isClosed(), "Minecraft pipeline context is closed immediately");
                assertTrue(negotiated.session().isOpen(),
                        "client relay must still be able to drain and FIN after the Minecraft channel goes inactive");
            } finally {
                negotiated.close();
            }
            assertFalse(negotiated.session().isOpen(), "Negotiated.close closes the session once pump() has returned");
        }
    }

    @Test
    @Timeout(40)
    void explicitContextCloseAfterRelayChannelInactiveStillClosesSessionForRemoteAbort() throws Exception {
        try (ServerHandle server = startServer(stream -> { }, stream -> { })) {
            QuicConnectionNegotiator.Negotiated negotiated = QuicConnectionNegotiator.negotiatePacketV2(
                    "play.example.test", 25565, "localhost", server.port(), identity.pin(),
                    Duration.ofSeconds(3), Duration.ofSeconds(10), ProtocolLimits.DEFAULT);
            try {
                negotiated.context().onChannelInactive();
                assertTrue(negotiated.context().isClosed());
                assertTrue(negotiated.session().isOpen());
                // StreamRelay's 2C remoteAbort calls context.close() after channelInactive may have
                // already marked the pipeline state CLOSED; it must still close the QUIC session.
                negotiated.context().close();
                assertFalse(negotiated.session().isOpen(),
                        "explicit context.close()/remoteAbort after channelInactive must still close the transport");
            } finally {
                negotiated.close();
            }
        }
    }

    @Test
    @Timeout(30)
    void pinMismatchIsASecurityFailureAndNotAFallback() throws Exception {
        AtomicInteger v2Calls = new AtomicInteger();
        try (ServerHandle server = startServer(stream -> { }, stream -> v2Calls.incrementAndGet())) {
            CertificatePin wrongPin = CertificatePin.ofHex("00".repeat(32));
            QuicSecurityException failure = assertThrows(QuicSecurityException.class, () ->
                    QuicConnectionNegotiator.negotiatePacketV2("play.example.test", 25565, "localhost", server.port(),
                            wrongPin, Duration.ofSeconds(2), Duration.ofSeconds(10), ProtocolLimits.DEFAULT));
            assertFalse(failure.fallbackAllowed());
            assertEquals(0, v2Calls.get(), "no stream should reach the v2 handler after a pin failure");
        }
    }

    @Test
    @Timeout(30)
    void serverWithoutPacketV2AlpnResultsInFallbackAllowedUnavailable() throws Exception {
        try (ServerHandle server = startServer(stream -> { }, null)) {
            QuicTransportException failure = assertThrows(QuicTransportException.class, () ->
                    QuicConnectionNegotiator.negotiatePacketV2("play.example.test", 25565, "localhost", server.port(),
                            identity.pin(), Duration.ofMillis(400), Duration.ofSeconds(10), ProtocolLimits.DEFAULT));
            assertTrue(failure.fallbackAllowed(), "ALPN mismatch is ordinary unavailability; caller may fall back");
        }
    }

    @Test
    @Timeout(40)
    void negotiatorAttachesClientDiagnosticsWithQuicStatsAndCleansUpOnClose() throws Exception {
        LsfDiagnosticsManager.resetForTests();
        try (ServerHandle server = startServer(stream -> { }, stream -> { })) {
            QuicConnectionNegotiator.Negotiated first = QuicConnectionNegotiator.negotiatePacketV2(
                    "diag.example.test", 25565, "localhost", server.port(), identity.pin(),
                    Duration.ofSeconds(3), Duration.ofSeconds(10), ProtocolLimits.DEFAULT);
            LsfConnectionContext firstContext = first.context();
            try {
                LsfTransportMetrics snapshot = LsfDiagnosticsManager.snapshot();
                assertEquals(1, snapshot.activeConnections());
                LsfConnectionSnapshot connection = snapshot.connections().get(0);
                assertEquals(firstContext.id(), connection.id());
                assertEquals(LsfRole.CLIENT, connection.role());
                assertEquals(TransportMode.QUIC_PACKET_V2, connection.mode());
                assertEquals("ACTIVE", connection.state());
                assertEquals(1, connection.reconnectOrdinal());
                assertTrue(connection.quic().available(), "Kwik statistics must be sampled for a client session");
                assertTrue(connection.quic().packetsSent() >= 0L);
                assertEquals(0L, snapshot.reconnectCount());
            } finally {
                first.close();
            }
            assertEquals(0, LsfDiagnosticsManager.snapshot().activeConnections());
            assertEquals(1L, LsfDiagnosticsManager.snapshot().totalConnectionsClosed());

            QuicConnectionNegotiator.Negotiated second = QuicConnectionNegotiator.negotiatePacketV2(
                    "diag.example.test", 25565, "localhost", server.port(), identity.pin(),
                    Duration.ofSeconds(3), Duration.ofSeconds(10), ProtocolLimits.DEFAULT);
            try {
                LsfTransportMetrics snapshot = LsfDiagnosticsManager.snapshot();
                assertEquals(1, snapshot.activeConnections());
                assertEquals(2, snapshot.connections().get(0).reconnectOrdinal());
                assertEquals(1L, snapshot.reconnectCount());
            } finally {
                second.close();
            }
            assertEquals(0, LsfDiagnosticsManager.snapshot().activeConnections());
        } finally {
            LsfDiagnosticsManager.resetForTests();
        }
    }

    private static ServerHandle startServer(Consumer<QuicStream> v1Handler, Consumer<QuicStream> v2Handler) throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "packet-v2-negotiation-test");
            t.setDaemon(true);
            return t;
        });
        QuicServerTransport.Builder builder = QuicServerTransport.builder()
                .port(0)
                .bindAddress(InetAddress.getByName("127.0.0.1"))
                .alpn(QuicProtocol.ALPN)
                .keyMaterial(identity)
                .executor(executor)
                .streamHandler(v1Handler)
                .handshakeTimeout(Duration.ofSeconds(3))
                .idleTimeout(Duration.ofSeconds(15));
        if (v2Handler != null) {
            builder.additionalProtocol(QuicProtocol.ALPN_PACKET_V2, v2Handler);
        }
        try {
            return new ServerHandle(builder.start(), executor);
        } catch (Exception e) {
            executor.shutdownNow();
            throw e;
        }
    }

    private record ServerHandle(QuicServerTransport transport, ExecutorService executor) implements AutoCloseable {
        int port() {
            return transport.port();
        }

        @Override
        public void close() {
            transport.close();
            executor.shutdownNow();
        }
    }
}

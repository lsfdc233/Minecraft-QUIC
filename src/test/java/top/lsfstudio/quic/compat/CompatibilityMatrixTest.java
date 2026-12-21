package top.lsfstudio.quic.compat;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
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
import top.lsfstudio.quic.transport.QuicClientOptions;
import top.lsfstudio.quic.transport.QuicClientSession;
import top.lsfstudio.quic.transport.QuicClientTransport;
import top.lsfstudio.quic.transport.QuicSecurityException;
import top.lsfstudio.quic.transport.QuicServerTransport;
import top.lsfstudio.quic.transport.QuicTls;
import top.lsfstudio.quic.transport.QuicTransportException;
import top.lsfstudio.quic.transport.SecurityFailureReason;
import top.lsfstudio.quic.transport.TransportFailureKind;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 4F compatibility matrix — the automatically verifiable, transport-level rows.
 *
 * <p>Each server variant registers exactly the ALPN protocols an older/newer mod build
 * would offer: {@code lsf-quic/1} (raw tunnel, present in every server build),
 * {@code lsf-quic/2} (Phase 2C packet-aware, opt-in) and {@code lsf-quic/3} (Phase 2D
 * multi-stream, opt-in). Clients try the layers in the same order the client bridge
 * does: /3 then /2 then /1. A layer that the server does not offer must fail as an
 * ordinary, fallback-allowed {@code QUIC} availability failure and must not invoke any
 * handler; the next layer must still work. Pin mismatches must never be fallback-allowed.</p>
 *
 * <p><b>Scope:</b> real Kwik QUIC over loopback UDP, configured ALPN sets, and the
 * existing {@link QuicTransportException#fallbackAllowed()} policy. It does NOT execute
 * Minecraft/NeoForge, so it cannot verify "no mod client", TCP socket fallback inside
 * {@code QuicClientBridge}, or the NeoForge config switches themselves. Those matrix
 * rows are explicitly marked as not auto-verified in docs/testing-phase4f-compat.md.</p>
 */
class CompatibilityMatrixTest {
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

    /**
     * "Old server": only the raw-tunnel ALPN exists (equivalent to server.packet_aware=false,
     * the default, or a Phase 1-only mod build). A modern client tries /3, /2 and finally
     * /1, matching the real client fallback chain before TCP would be considered.
     */
    @Test
    @Timeout(45)
    void oldServerOnlyOffersV1AndModernClientDowngradesToV1AfterTwoFallbackAllowedFailures() throws Exception {
        try (MatrixServer server = startServer(Capability.LEGACY_V1)) {
            QuicTransportException v3Failure = assertUnavailableFallback("multi-stream (lsf-quic/3) on a v1-only server", () ->
                    negotiateMulti(server.port(), Duration.ofMillis(500), Duration.ofSeconds(15), identity.pin()));
            QuicTransportException v2Failure = assertUnavailableFallback("packet-aware (lsf-quic/2) on a v1-only server", () ->
                    negotiatePacket(server.port(), Duration.ofMillis(500), Duration.ofSeconds(15), identity.pin()));
            assertTrue(v3Failure.failureKind() != TransportFailureKind.PIN_MISMATCH
                            && v2Failure.failureKind() != TransportFailureKind.PIN_MISMATCH,
                    "capability mismatch must never be misreported as a pin failure");
            assertEquals(0, server.v2Calls.get(), "the unoffered v2 handler must never run");
            assertEquals(0, server.v3Connections.get(), "the unoffered v3 handler must never run");

            // Final QUIC layer: the raw Phase 1 tunnel is still offered by the old server.
            assertRawEcho(server.port());
            assertEquals(1, server.v1Calls.get());
            assertEquals(0, server.v2Calls.get());
            assertEquals(0, server.v3Connections.get());
        }
    }

    /** "Previous minor version server": offers v1 and v2 but not v3 → modern client settles on v2. */
    @Test
    @Timeout(45)
    void packetV2ServerLetsModernClientFallFromV3ToV2AndPacketFramesStillEcho() throws Exception {
        try (MatrixServer server = startServer(Capability.PACKET_V2)) {
            assertUnavailableFallback("multi-stream (lsf-quic/3) on a v1+v2 server", () ->
                    negotiateMulti(server.port(), Duration.ofMillis(500), Duration.ofSeconds(15), identity.pin()));
            assertEquals(0, server.v3Connections.get(), "no v3 handler may be invoked on a v1+v2 server");

            QuicConnectionNegotiator.Negotiated negotiated = negotiatePacket(server.port(),
                    Duration.ofSeconds(5), Duration.ofSeconds(15), identity.pin());
            try (negotiated) {
                assertEquals(TransportMode.QUIC_PACKET_V2, negotiated.context().mode());
                FrameInputStream input = new FrameInputStream(negotiated.session().stream().getInputStream(), LIMITS);
                byte[] payload = "packet-v2-echo-after-v3-fallback".getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(payload, roundTrip(negotiated, input, 1L, payload).payload());
                assertEquals(1, server.v2Calls.get());
                assertEquals(0, server.v1Calls.get());
            }
        }
    }

    /** "New server": still accepts an old client that only knows the v1 raw tunnel. */
    @Test
    @Timeout(45)
    void modernServerStillAcceptsLegacyV1ClientWithRawTunnel() throws Exception {
        try (MatrixServer server = startServer(Capability.MULTI_V3)) {
            assertRawEcho(server.port());
            assertEquals(1, server.v1Calls.get());
            assertEquals(0, server.v2Calls.get(), "a v1 client must not accidentally enter the v2 handler");
            assertEquals(0, server.v3Connections.get());
        }
    }

    /** "New server": a v2 packet-aware client still works when v3 is also offered. */
    @Test
    @Timeout(45)
    void modernServerStillAcceptsPacketAwareV2Client() throws Exception {
        try (MatrixServer server = startServer(Capability.MULTI_V3)) {
            QuicConnectionNegotiator.Negotiated negotiated = negotiatePacket(server.port(),
                    Duration.ofSeconds(5), Duration.ofSeconds(15), identity.pin());
            try (negotiated) {
                FrameInputStream input = new FrameInputStream(negotiated.session().stream().getInputStream(), LIMITS);
                byte[] payload = "v2-client-on-v3-server".getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(payload, roundTrip(negotiated, input, 1L, payload).payload());
                assertEquals(1, server.v2Calls.get());
                assertEquals(0, server.v3Connections.get());
                assertEquals(0, server.v1Calls.get());
            }
        }
    }

    /** New client + new server: v3 five-stream handshake and per-stream Frame traffic work. */
    @Test
    @Timeout(60)
    void latestClientAndServerUseFiveStreamV3Path() throws Exception {
        try (MatrixServer server = startServer(Capability.MULTI_V3)) {
            QuicConnectionNegotiator.NegotiatedMulti negotiated = negotiateMulti(server.port(),
                    Duration.ofSeconds(5), Duration.ofSeconds(15), identity.pin());
            try (negotiated) {
                assertEquals(TransportMode.QUIC_MULTISTREAM_V2, negotiated.context().mode());
                assertTrue(negotiated.session().manager().isReady());
                assertEquals(5, negotiated.session().streamIds().size());
                LsfServerStreamGroup group = server.groups.values().stream().findFirst()
                        .orElseThrow(() -> new AssertionError("v3 connection did not create a server group"));
                assertTrue(group.awaitReady(Duration.ofSeconds(6)), "server-side five-stream group must become READY");
                assertEquals(5, server.v3Streams.get());
                assertEquals(1, server.v3Connections.get());

                byte[] payload = "five-stream-v3-echo".getBytes(StandardCharsets.UTF_8);
                Frame outbound = negotiated.session().router().newOutboundPacketFrame(StreamType.REALTIME, 0x11, payload);
                negotiated.session().writeFrame(outbound);
                Frame received = group.input(StreamType.REALTIME).readRequired();
                assertEquals(outbound, received);

                Frame reply = group.router().newOutboundPacketFrame(StreamType.REALTIME, 0x12, payload);
                FrameStreams.writeFrameAndFlush(group.stream(StreamType.REALTIME).getOutputStream(), reply, LIMITS);
                Frame receivedReply = negotiated.session().input(StreamType.REALTIME).readRequired();
                assertArrayEquals(payload, receivedReply.payload());
                assertEquals(2L, receivedReply.sequence());

                assertEquals(0, server.v1Calls.get());
                assertEquals(0, server.v2Calls.get());
            }
        }
    }

    /**
     * Pin error row: a wrong pin is a security failure at every ALPN layer, never
     * reports fallbackAllowed, never invokes any server side handler, and does not
     * damage the server for a subsequent correctly pinned client.
     */
    @Test
    @Timeout(60)
    void wrongPinIsRejectedAtEveryAlpnLayerWithoutFallbackAndWithoutHandlerInvocation() throws Exception {
        try (MatrixServer server = startServer(Capability.MULTI_V3)) {
            CertificatePin wrongPin = CertificatePin.ofHex("00".repeat(32));

            QuicTransportException v1 = assertThrows(QuicTransportException.class, () ->
                    QuicClientTransport.connect("127.0.0.1", server.port(), wrongPin, rawOptions(Duration.ofSeconds(4))));
            assertPinRejected(v1, "lsf-quic/1");

            QuicTransportException v2 = assertThrows(QuicTransportException.class, () ->
                    negotiatePacket(server.port(), Duration.ofSeconds(4), Duration.ofSeconds(15), wrongPin));
            assertPinRejected(v2, "lsf-quic/2");

            QuicTransportException v3 = assertThrows(QuicTransportException.class, () ->
                    negotiateMulti(server.port(), Duration.ofSeconds(4), Duration.ofSeconds(15), wrongPin));
            assertPinRejected(v3, "lsf-quic/3");

            assertEquals(0, server.v1Calls.get(), "raw tunnel handler must not run after pin mismatch");
            assertEquals(0, server.v2Calls.get(), "packet handler must not run after pin mismatch");
            assertEquals(0, server.v3Connections.get(), "multi-stream handler must not run after pin mismatch");
            assertEquals(0, server.v3Streams.get());
            assertTrue(server.groups.isEmpty());

            // The same server must still serve a correctly pinned client after the three rejections.
            QuicConnectionNegotiator.Negotiated good = negotiatePacket(server.port(),
                    Duration.ofSeconds(5), Duration.ofSeconds(15), identity.pin());
            try (good) {
                FrameInputStream input = new FrameInputStream(good.session().stream().getInputStream(), LIMITS);
                byte[] payload = "good-pin-after-rejections".getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(payload, roundTrip(good, input, 1L, payload).payload());
                assertEquals(1, server.v2Calls.get());
            }
        }
    }

    // ------------------------------------------------------------------ assertions & helpers

    private static QuicTransportException assertUnavailableFallback(String label, Executable action) {
        QuicTransportException failure = assertThrows(QuicTransportException.class, action,
                label + " must fail as QuicTransportException");
        System.out.println("[4f-matrix] " + label + " -> " + failure.getClass().getSimpleName()
                + " kind=" + failure.failureKind() + " fallbackAllowed=" + failure.fallbackAllowed()
                + " message=" + failure.getMessage());
        assertFalse(failure.isSecurityFailure(), label + " must not be a security failure");
        assertEquals(QuicTransportException.Category.UNAVAILABLE, failure.category(), label);
        assertTrue(failure.fallbackAllowed(), label + " must allow continuing to the next transport layer");
        assertTrue(List.of(TransportFailureKind.QUIC_TIMEOUT, TransportFailureKind.NO_QUIC_LISTENER,
                        TransportFailureKind.ALPN_MISMATCH, TransportFailureKind.NETWORK_UNAVAILABLE)
                        .contains(failure.failureKind()),
                label + " must stay in a broad availability kind, got " + failure.failureKind());
        return failure;
    }

    private static void assertPinRejected(QuicTransportException failure, String layer) {
        QuicSecurityException security = assertInstanceOf(QuicSecurityException.class, failure,
                layer + " wrong pin must raise QuicSecurityException");
        assertEquals(SecurityFailureReason.PIN_MISMATCH, security.reason(), layer);
        assertEquals(TransportFailureKind.PIN_MISMATCH, security.failureKind(), layer);
        assertEquals(QuicTransportException.Category.SECURITY, security.category(), layer);
        assertTrue(security.isSecurityFailure(), layer);
        assertFalse(security.fallbackAllowed(), layer + " pin mismatch must never allow TCP fallback");
    }

    private static QuicConnectionNegotiator.NegotiatedMulti negotiateMulti(int port, Duration connectTimeout,
                                                                         Duration idleTimeout, CertificatePin pin)
            throws QuicTransportException {
        return QuicConnectionNegotiator.negotiateMultiStreamV2(LOGICAL_HOST, LOGICAL_PORT, "127.0.0.1", port,
                pin, connectTimeout, idleTimeout, LIMITS);
    }

    private static QuicConnectionNegotiator.Negotiated negotiatePacket(int port, Duration connectTimeout,
                                                                       Duration idleTimeout, CertificatePin pin)
            throws QuicTransportException {
        return QuicConnectionNegotiator.negotiatePacketV2(LOGICAL_HOST, LOGICAL_PORT, "127.0.0.1", port,
                pin, connectTimeout, idleTimeout, LIMITS);
    }

    private static Frame roundTrip(QuicConnectionNegotiator.Negotiated negotiated, FrameInputStream input,
                                   long sequence, byte[] payload) throws Exception {
        Frame frame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.CONTROL, 0, sequence, 0L, 0x01, payload);
        FrameStreams.writeFrameAndFlush(negotiated.session().stream().getOutputStream(), frame, LIMITS);
        Frame reply = input.readRequired();
        assertEquals(sequence, reply.sequence());
        return reply;
    }

    private static QuicClientOptions rawOptions(Duration connectTimeout) {
        return QuicClientOptions.builder()
                .alpn(QuicProtocol.ALPN)
                .connectTimeout(connectTimeout)
                .idleTimeout(Duration.ofSeconds(15))
                .build();
    }

    private static void assertRawEcho(int port) throws Exception {
        byte[] payload = "raw-v1-tunnel-echo".getBytes(StandardCharsets.UTF_8);
        try (QuicClientSession session = QuicClientTransport.connect(
                "127.0.0.1", port, identity.pin(), rawOptions(Duration.ofSeconds(5)))) {
            assertTrue(session.isOpen());
            OutputStream output = session.stream().getOutputStream();
            output.write(payload);
            output.flush();
            byte[] received = session.stream().getInputStream().readNBytes(payload.length);
            assertArrayEquals(payload, received);
            output.close();
        }
    }

    private static ExecutorService serverExecutor() {
        return Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "4f-matrix-server");
            thread.setDaemon(true);
            return thread;
        });
    }

    private enum Capability { LEGACY_V1, PACKET_V2, MULTI_V3 }

    private static MatrixServer startServer(Capability capability) throws IOException {
        ExecutorService executor = serverExecutor();
        AtomicInteger v1Calls = new AtomicInteger();
        AtomicInteger v2Calls = new AtomicInteger();
        AtomicInteger v3Connections = new AtomicInteger();
        AtomicInteger v3Streams = new AtomicInteger();
        Map<QuicConnection, LsfServerStreamGroup> groups = new ConcurrentHashMap<>();
        try {
            QuicServerTransport.Builder builder = QuicServerTransport.builder()
                    .port(0)
                    .bindAddress(LOOPBACK)
                    .alpn(QuicProtocol.ALPN)
                    .keyMaterial(identity)
                    .executor(executor)
                    .streamHandler(stream -> {
                        v1Calls.incrementAndGet();
                        echoRaw(stream);
                    })
                    .handshakeTimeout(Duration.ofSeconds(5))
                    .idleTimeout(Duration.ofSeconds(20))
                    .maxBidirectionalStreams(8)
                    .maxTotalBidirectionalStreams(8);
            if (capability.ordinal() >= Capability.PACKET_V2.ordinal()) {
                builder.additionalProtocol(QuicProtocol.ALPN_PACKET_V2, stream -> {
                    v2Calls.incrementAndGet();
                    echoFrames(stream);
                });
            }
            if (capability == Capability.MULTI_V3) {
                builder.additionalProtocol(QuicProtocol.ALPN_MULTI_STREAM_V2,
                        new QuicServerTransport.ConnectionStreamHandler() {
                            @Override
                            public void accept(QuicConnection connection, QuicStream stream) {
                                v3Streams.incrementAndGet();
                                groups.computeIfAbsent(connection, owner -> {
                                    v3Connections.incrementAndGet();
                                    return new LsfServerStreamGroup(owner, LIMITS);
                                }).acceptStream(stream);
                            }
                        });
            }
            QuicServerTransport transport = builder.start();
            return new MatrixServer(transport, executor, groups, v1Calls, v2Calls, v3Connections, v3Streams);
        } catch (IOException | RuntimeException e) {
            executor.shutdownNow();
            throw e;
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
            // Client-side assertions decide whether the exchange succeeded.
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
            // Client-side assertions decide whether the exchange succeeded.
        }
    }

    private static final class MatrixServer implements AutoCloseable {
        final QuicServerTransport transport;
        final ExecutorService executor;
        final Map<QuicConnection, LsfServerStreamGroup> groups;
        final AtomicInteger v1Calls;
        final AtomicInteger v2Calls;
        final AtomicInteger v3Connections;
        final AtomicInteger v3Streams;

        MatrixServer(QuicServerTransport transport, ExecutorService executor,
                     Map<QuicConnection, LsfServerStreamGroup> groups,
                     AtomicInteger v1Calls, AtomicInteger v2Calls,
                     AtomicInteger v3Connections, AtomicInteger v3Streams) {
            this.transport = transport;
            this.executor = executor;
            this.groups = groups;
            this.v1Calls = v1Calls;
            this.v2Calls = v2Calls;
            this.v3Connections = v3Connections;
            this.v3Streams = v3Streams;
        }

        int port() {
            return transport.port();
        }

        @Override
        public void close() {
            for (LsfServerStreamGroup group : groups.values()) {
                group.close();
            }
            transport.close();
            executor.shutdownNow();
        }
    }
}

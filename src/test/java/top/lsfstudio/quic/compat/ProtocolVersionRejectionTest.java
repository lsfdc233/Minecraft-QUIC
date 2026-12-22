package top.lsfstudio.quic.compat;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import top.lsfstudio.quic.connection.QuicConnectionNegotiator;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameFormatException;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamInit;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;
import top.lsfstudio.quic.stream.FrameStreams;
import top.lsfstudio.quic.stream.LsfServerStreamGroup;
import top.lsfstudio.quic.transport.CertificatePin;
import top.lsfstudio.quic.transport.QuicClientOptions;
import top.lsfstudio.quic.transport.QuicClientSession;
import top.lsfstudio.quic.transport.QuicClientTransport;
import top.lsfstudio.quic.transport.QuicServerTransport;
import top.lsfstudio.quic.transport.QuicTls;
import top.lsfstudio.quic.transport.QuicTransportException;
import top.lsfstudio.quic.transport.TransportFailureKind;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Phase 6B: real loopback QUIC tests for version / unknown-capability rejection.
 *
 * <p>These complement {@link CompatibilityMatrixTest}: that class covers old/new ALPN
 * combinations. This class covers what happens when the transport token matches but the
 * peer sends an unknown frame version, an unknown frame type, unknown flags or an unknown
 * StreamInit version. In every case the protocol error must be rejected, never ignored
 * or guessed, and only {@code lsf-quic/2} / {@code lsf-quic/3} handlers may see those
 * bytes. Only loopback sockets are used; no Minecraft/NeoForge process is started.</p>
 */
class ProtocolVersionRejectionTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;
    private static final InetAddress LOOPBACK = loopback();
    private static final String LOGICAL_HOST = "freeze.example.test";
    private static final int LOGICAL_PORT = 25565;
    private static final byte[] NONCE = new byte[16];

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
     * An unknown ALPN token must not match any registered handler (not /1, /2 or /3) and
     * must remain a fallback-allowed availability failure. A known token still works
     * after the unknown-token attempt.
     */
    @Test
    @Timeout(45)
    void unknownAlpnTokenIsRejectedWithoutSelectingAnyKnownHandler() throws Exception {
        try (FreezeServer server = FreezeServer.start(V3Mode.REAL_GROUP)) {
            QuicClientOptions unknown = QuicClientOptions.builder()
                    .alpn("lsf-quic/99")
                    .connectTimeout(Duration.ofMillis(800))
                    .idleTimeout(Duration.ofSeconds(10))
                    .build();
            QuicTransportException failure = assertThrows(QuicTransportException.class, () ->
                    QuicClientTransport.connect("127.0.0.1", server.port(), identity.pin(), unknown));
            assertFalse(failure.isSecurityFailure());
            assertEquals(QuicTransportException.Category.UNAVAILABLE, failure.category());
            assertTrue(failure.fallbackAllowed(), "unknown capability must allow trying the next transport layer");
            assertTrue(List.of(TransportFailureKind.QUIC_TIMEOUT, TransportFailureKind.NO_QUIC_LISTENER,
                            TransportFailureKind.ALPN_MISMATCH, TransportFailureKind.NETWORK_UNAVAILABLE)
                            .contains(failure.failureKind()),
                    "unknown ALPN must surface as an availability failure, got " + failure.failureKind());
            assertEquals(0, server.v1Calls.get(), "unknown ALPN must not reach the /1 handler");
            assertEquals(0, server.v2Calls.get(), "unknown ALPN must not reach the /2 handler");
            assertEquals(0, server.v3Connections.get(), "unknown ALPN must not reach the /3 handler");
            assertEquals(0, server.v3Streams.get());

            // The server is still usable through a known, correctly pinned capability.
            QuicConnectionNegotiator.Negotiated negotiated = negotiatePacket(server.port());
            try (negotiated) {
                FrameInputStream input = new FrameInputStream(negotiated.session().stream().getInputStream(), LIMITS);
                byte[] payload = "after-unknown-alpn".getBytes(StandardCharsets.UTF_8);
                Frame frame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.CONTROL, 0, 1L, 0L, 1, payload);
                FrameStreams.writeFrameAndFlush(negotiated.session().stream().getOutputStream(), frame, LIMITS);
                Frame reply = input.readRequired();
                assertArrayEquals(payload, reply.payload());
                assertEquals(1L, reply.sequence());
            }
        }
    }

    /**
     * On an established ALPN lsf-quic/2 stream, every unknown or unsupported wire value
     * must fail decoding with its stable ErrorCode before any frame is delivered.
     */
    @Test
    @Timeout(60)
    void malformedOrUnknownPacketV2FramesAreRejectedByTheCodecWithoutDelivery() throws Exception {
        try (FreezeServer server = FreezeServer.start(V3Mode.REAL_GROUP)) {
            Frame valid = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.CONTROL, 0,
                    1L, 0L, 1, new byte[]{0x01});
            byte[] base = FrameCodec.encode(valid, LIMITS);

            record Case(String label, byte[] wire, FrameFormatException.ErrorCode expected) {
            }
            List<Case> cases = List.of(
                    new Case("frame version 3", mutate(base, 2, 3), FrameFormatException.ErrorCode.UNSUPPORTED_VERSION),
                    new Case("frame type 99", mutate(base, 3, 99), FrameFormatException.ErrorCode.UNSUPPORTED_FRAME_TYPE),
                    new Case("undefined flags 0x80", mutate(base, 4, 0x80), FrameFormatException.ErrorCode.UNSUPPORTED_FLAGS),
                    new Case("stream type 9", mutate(base, 5, 9), FrameFormatException.ErrorCode.UNSUPPORTED_STREAM_TYPE),
                    new Case("priority 4", mutate(base, 6, 4), FrameFormatException.ErrorCode.INVALID_PRIORITY),
                    new Case("sequence 0", zeroSequence(base), FrameFormatException.ErrorCode.INVALID_SEQUENCE));

            QuicClientOptions options = QuicClientOptions.builder()
                    .alpn(QuicProtocol.ALPN_PACKET_V2)
                    .connectTimeout(Duration.ofSeconds(3))
                    .idleTimeout(Duration.ofSeconds(15))
                    .build();

            for (Case c : cases) {
                try (QuicClientSession session = QuicClientTransport.connect(
                        "127.0.0.1", server.port(), identity.pin(), options)) {
                    OutputStream output = session.stream().getOutputStream();
                    output.write(c.wire());
                    output.flush();
                    Object outcome = server.v2Outcomes.poll(5, TimeUnit.SECONDS);
                    assertEquals(c.expected(), outcome, c.label()
                            + ": the v2 decoder must reject this wire value with its stable error code");
                }
            }
            assertEquals(cases.size(), server.v2Calls.get());
            assertTrue(server.v2Frames.isEmpty(),
                    "no malformed/unknown frame may be delivered as a decoded MINECRAFT_PACKET frame");
        }
    }

    /**
     * A StreamInit with an unsupported init version or embedded Frame version is not
     * answerable by the frozen decoder. The current server therefore aborts that new
     * QUIC stream without binding it and without sending any ACCEPT/reply bytes; the
     * group must never become READY from it.
     */
    @Test
    @Timeout(60)
    void unsupportedStreamInitVersionsAbortTheNewStreamWithoutBindingOrReplying() throws Exception {
        assertUnsupportedStreamInitAborts("StreamInit init version 2", 2, 2);
        assertUnsupportedStreamInitAborts("StreamInit embedded Frame version 3", 1, 3);
    }

    private static void assertUnsupportedStreamInitAborts(String label, int initVersion, int frameVersion) throws Exception {
        try (FreezeServer server = FreezeServer.start(V3Mode.REAL_GROUP)) {
            QuicClientOptions options = QuicClientOptions.builder()
                    .alpn(QuicProtocol.ALPN_MULTI_STREAM_V2)
                    .connectTimeout(Duration.ofSeconds(3))
                    .idleTimeout(Duration.ofSeconds(15))
                    .build();
            try (QuicClientSession session = QuicClientTransport.connect(
                    "127.0.0.1", server.port(), identity.pin(), options)) {
                byte[] payload = StreamInit.request(StreamType.CONTROL, NONCE).encode();
                payload[4] = (byte) initVersion;
                payload[6] = (byte) frameVersion;
                Frame bad = new Frame(FrameType.HANDSHAKE, 0, StreamType.CONTROL, 0, 1L, 0L, 0, payload);
                OutputStream output = session.stream().getOutputStream();
                output.write(FrameCodec.encode(bad, LIMITS));
                output.flush();

                ExecutorService probe = Executors.newSingleThreadExecutor(r -> {
                    Thread thread = new Thread(r, "p6b-stream-init-probe");
                    thread.setDaemon(true);
                    return thread;
                });
                try {
                    Future<Integer> firstByte = probe.submit(() -> {
                        try {
                            return session.stream().getInputStream().read();
                        } catch (IOException e) {
                            return -2;
                        }
                    });
                    Integer value;
                    try {
                        value = firstByte.get(8, TimeUnit.SECONDS);
                    } catch (TimeoutException timeout) {
                        fail(label + ": server neither aborted the stream nor replied within 8 s");
                        return;
                    } catch (ExecutionException e) {
                        fail(label + ": unexpected probe failure: " + e.getCause(), e.getCause());
                        return;
                    }
                    assertTrue(value == -1 || value == -2,
                            label + ": unsupported StreamInit must be aborted, not answered with bytes (first byte="
                                    + value + ")");
                } finally {
                    probe.shutdownNow();
                }

                LsfServerStreamGroup group = awaitGroup(server, label);
                assertFalse(group.isReady(), label + ": group must not become READY from a rejected version");
                assertTrue(group.streams().isEmpty(), label + ": no logical stream may be bound by a rejected version");
            }
        }
    }

    /**
     * A server that rejects the /3 StreamInit with a structured REJECT must make the
     * client see an ordinary UNAVAILABLE/PROTOCOL_INCOMPATIBLE failure (not SECURITY),
     * after which the same client can fall back to the /2 packet-aware layer.
     *
     * <p>The current server aborts on an unsupported init/frame version before a REJECT
     * can be generated; this handler simulates a peer policy that returns the reserved
     * UNSUPPORTED_INIT_VERSION status, exercising the client-side ladder.</p>
     */
    @Test
    @Timeout(60)
    void streamInitRejectOnV3FallsBackAsUnavailableAndV2PacketTransportStillWorks() throws Exception {
        try (FreezeServer server = FreezeServer.start(V3Mode.REJECT_INIT)) {
            QuicTransportException failure = assertThrows(QuicTransportException.class, () ->
                    QuicConnectionNegotiator.negotiateMultiStreamV2(LOGICAL_HOST, LOGICAL_PORT, "127.0.0.1",
                            server.port(), identity.pin(), Duration.ofSeconds(2), Duration.ofSeconds(15), LIMITS));
            assertFalse(failure.isSecurityFailure());
            assertEquals(QuicTransportException.Category.UNAVAILABLE, failure.category());
            assertTrue(failure.fallbackAllowed(), "a StreamInit rejection must allow falling back to /2 or TCP");
            assertEquals(TransportFailureKind.PROTOCOL_INCOMPATIBLE, failure.failureKind());
            assertEquals(1, server.v3Connections.get(), "the /3 handler must have seen the attempt");
            assertEquals(0, server.v2Calls.get(), "no /2 handler may run before the client tries that layer");

            QuicConnectionNegotiator.Negotiated negotiated = negotiatePacket(server.port());
            try (negotiated) {
                FrameInputStream input = new FrameInputStream(negotiated.session().stream().getInputStream(), LIMITS);
                byte[] payload = "v2-after-v3-stream-init-reject".getBytes(StandardCharsets.UTF_8);
                Frame frame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.CONTROL, 0, 1L, 0L, 0x2A, payload);
                FrameStreams.writeFrameAndFlush(negotiated.session().stream().getOutputStream(), frame, LIMITS);
                Frame reply = input.readRequired();
                assertArrayEquals(payload, reply.payload());
                assertEquals(1L, reply.sequence());
                assertEquals(1, server.v2Calls.get());
            }
        }
    }

    // ------------------------------------------------------------------ helpers & loopback server

    private static QuicConnectionNegotiator.Negotiated negotiatePacket(int port) throws QuicTransportException {
        return QuicConnectionNegotiator.negotiatePacketV2(LOGICAL_HOST, LOGICAL_PORT, "127.0.0.1", port,
                identity.pin(), Duration.ofSeconds(3), Duration.ofSeconds(15), LIMITS);
    }

    private static byte[] mutate(byte[] base, int index, int value) {
        byte[] copy = base.clone();
        copy[index] = (byte) value;
        return copy;
    }

    private static byte[] zeroSequence(byte[] base) {
        byte[] copy = base.clone();
        Arrays.fill(copy, 7, 11, (byte) 0);
        return copy;
    }

    private static LsfServerStreamGroup awaitGroup(FreezeServer server, String label) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            if (!server.groups.isEmpty()) {
                return server.groups.values().iterator().next();
            }
            Thread.sleep(10);
        }
        fail(label + ": server did not create an LsfServerStreamGroup");
        return null;
    }

    private enum V3Mode { REAL_GROUP, REJECT_INIT }

    private static final class FreezeServer implements AutoCloseable {
        final ExecutorService executor;
        final Map<QuicConnection, LsfServerStreamGroup> groups = new ConcurrentHashMap<>();
        final AtomicInteger v1Calls = new AtomicInteger();
        final AtomicInteger v2Calls = new AtomicInteger();
        final AtomicInteger v3Connections = new AtomicInteger();
        final AtomicInteger v3Streams = new AtomicInteger();
        final BlockingQueue<Object> v2Outcomes = new LinkedBlockingQueue<>();
        final List<Frame> v2Frames = new CopyOnWriteArrayList<>();
        QuicServerTransport transport;

        private FreezeServer(ExecutorService executor) {
            this.executor = executor;
        }

        int port() {
            return transport.port();
        }

        static FreezeServer start(V3Mode mode) throws IOException {
            ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "p6b-freeze-server");
                thread.setDaemon(true);
                return thread;
            });
            FreezeServer server = new FreezeServer(executor);
            try {
                QuicServerTransport.Builder builder = QuicServerTransport.builder()
                        .port(0)
                        .bindAddress(LOOPBACK)
                        .alpn(QuicProtocol.ALPN)
                        .keyMaterial(identity)
                        .executor(executor)
                        .streamHandler(stream -> server.v1Calls.incrementAndGet())
                        .handshakeTimeout(Duration.ofSeconds(5))
                        .idleTimeout(Duration.ofSeconds(20))
                        .maxBidirectionalStreams(8)
                        .maxTotalBidirectionalStreams(8);
                builder.additionalProtocol(QuicProtocol.ALPN_PACKET_V2, server::handleV2);
                builder.additionalProtocol(QuicProtocol.ALPN_MULTI_STREAM_V2,
                        new QuicServerTransport.ConnectionStreamHandler() {
                            @Override
                            public void accept(QuicConnection connection, QuicStream stream) {
                                server.v3Streams.incrementAndGet();
                                if (mode == V3Mode.REAL_GROUP) {
                                    LsfServerStreamGroup group = server.groups.computeIfAbsent(connection, owner -> {
                                        server.v3Connections.incrementAndGet();
                                        return new LsfServerStreamGroup(owner, LIMITS);
                                    });
                                    group.acceptStream(stream);
                                } else {
                                    server.v3Connections.incrementAndGet();
                                    server.rejectInit(stream);
                                }
                            }

                            @Override
                            public void onConnectionClosed(QuicConnection connection) {
                                LsfServerStreamGroup group = server.groups.remove(connection);
                                if (group != null) {
                                    group.close();
                                }
                            }
                        });
                server.transport = builder.start();
                return server;
            } catch (IOException | RuntimeException e) {
                executor.shutdownNow();
                throw e;
            }
        }

        private void handleV2(QuicStream stream) {
            v2Calls.incrementAndGet();
            FrameInputStream input = new FrameInputStream(stream.getInputStream(), LIMITS);
            OutputStream output = stream.getOutputStream();
            try {
                Frame frame;
                while ((frame = input.readFrame()) != null) {
                    v2Frames.add(frame);
                    output.write(FrameCodec.encode(frame, LIMITS));
                    output.flush();
                }
                output.close();
            } catch (IOException e) {
                Throwable cause = e.getCause();
                v2Outcomes.add(cause instanceof FrameFormatException format
                        ? format.errorCode() : e);
            } catch (RuntimeException e) {
                v2Outcomes.add(e);
            }
        }

        private void rejectInit(QuicStream stream) {
            try {
                FrameInputStream input = new FrameInputStream(stream.getInputStream(), LIMITS);
                Frame request = input.readRequired();
                StreamInit decoded = StreamInit.decodeFromFrame(request);
                Frame reject = StreamInit.reject(decoded.streamType(), decoded.connectionNonce(),
                        StreamInit.Status.UNSUPPORTED_INIT_VERSION).toFrame(1L);
                FrameStreams.writeFrameAndFlush(stream.getOutputStream(), reject, LIMITS);
                stream.getOutputStream().close();
                stream.abortReading(LsfServerStreamGroup.PROTOCOL_ERROR);
            } catch (IOException | RuntimeException e) {
                try {
                    stream.abortReading(LsfServerStreamGroup.PROTOCOL_ERROR);
                } catch (RuntimeException ignored) {
                }
                try {
                    stream.resetStream(LsfServerStreamGroup.PROTOCOL_ERROR);
                } catch (RuntimeException ignored) {
                }
            }
        }

        @Override
        public void close() {
            for (LsfServerStreamGroup group : List.copyOf(groups.values())) {
                group.close();
            }
            groups.clear();
            if (transport != null) {
                transport.close();
            }
            executor.shutdownNow();
        }
    }
}

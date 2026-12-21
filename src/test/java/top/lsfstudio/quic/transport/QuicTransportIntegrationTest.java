package top.lsfstudio.quic.transport;

import org.junit.jupiter.api.BeforeAll;
import tech.kwik.core.QuicStream;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real loopback tests over Kwik 0.12.5 UDP sockets. No insecure option is used:
 * certificate checking is always enabled and identity is enforced by a SHA-256 pin.
 */
class QuicTransportIntegrationTest {

    private static final InetAddress LOOPBACK_V4;

    static {
        try {
            LOOPBACK_V4 = InetAddress.getByName("127.0.0.1");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static QuicTls.KeyMaterial identity;

    @BeforeAll
    static void generateIdentity() throws Exception {
        identity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(7));
        System.out.println("[transport-test] self-signed pin=" + identity.sha256Hex());
    }

    @Test
    @Timeout(45)
    void echoesMultiMegabytePayloadOverRealKwikBidirectionalStream() throws Exception {
        byte[] payload = new byte[4 * 1024 * 1024 + 137];
        new Random(0x515151L).nextBytes(payload);

        try (ServerHandle server = startServer(QuicServerTransport.DEFAULT_ALPN, echoHandler());
             QuicClientSession session = QuicClientTransport.connect("localhost", server.port(), identity.pin())) {
            assertTrue(session.isOpen());
            assertTrue(session.stream().isBidirectional());
            assertTrue(session.stream().isClientInitiatedBidirectional());
            assertEquals(0, session.streamId());
            byte[] echoed = exchange(session, payload);
            assertArrayEquals(payload, echoed);
            assertTrue(session.isOpen());
            System.out.println("[transport-test] echoed " + echoed.length + " bytes over stream id " + session.streamId());
        }
    }

    @Test
    @Timeout(30)
    void pinIsTheIdentitySoOtherHostNamesStillConnectWithCorrectPin() throws Exception {
        // The generated certificate has CN=localhost and SAN dNSName=localhost only.
        assertFalse(identity.certificate().getSubjectAlternativeNames().stream()
                        .anyMatch(entry -> "127.0.0.1".equals(entry.get(1))),
                "precondition: certificate must not be valid for 127.0.0.1 under hostname verification");

        try (ServerHandle server = startServer(QuicServerTransport.DEFAULT_ALPN, echoHandler());
             QuicClientSession session = QuicClientTransport.connect(
                     "127.0.0.1", server.port(), identity.pin())) {
            assertTrue(session.isOpen());
            byte[] payload = "hello via an IP host with a localhost certificate".getBytes();
            assertArrayEquals(payload, exchange(session, payload));
        }
    }

    @Test
    @Timeout(30)
    void wrongPinIsASecurityFailureThatForbidsFallback() throws Exception {
        try (ServerHandle server = startServer(QuicServerTransport.DEFAULT_ALPN, echoHandler())) {
            CertificatePin wrongPin = CertificatePin.forEndpoint("127.0.0.1", server.port(), "00".repeat(32));
            QuicClientOptions options = QuicClientOptions.builder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .build();

            QuicSecurityException failure = assertThrows(QuicSecurityException.class,
                    () -> QuicClientTransport.connect("127.0.0.1", server.port(), wrongPin, options));

            assertEquals(SecurityFailureReason.PIN_MISMATCH, failure.reason());
            assertEquals(TransportFailureKind.PIN_MISMATCH, failure.failureKind());
            assertEquals(QuicTransportException.Category.SECURITY, failure.category());
            assertTrue(failure.isSecurityFailure());
            assertFalse(failure.fallbackAllowed(), "a pinned identity mismatch must never allow TCP fallback");
            assertNotNull(failure.getCause());

            // The same server is still usable with the correct pin after the failed attempt.
            byte[] payload = "after wrong pin".getBytes();
            try (QuicClientSession session = QuicClientTransport.connect(
                    "127.0.0.1", server.port(), identity.pin(), options)) {
                assertArrayEquals(payload, exchange(session, payload));
            }

            // A pin scoped to another endpoint is a configuration/identity failure, also non-fallback.
            CertificatePin otherEndpointPin = CertificatePin.forEndpoint(
                    "another.example", server.port(), identity.pin().hex());
            QuicSecurityException scopeFailure = assertThrows(QuicSecurityException.class,
                    () -> QuicClientTransport.connect("127.0.0.1", server.port(), otherEndpointPin, options));
            assertEquals(SecurityFailureReason.PIN_SCOPE_MISMATCH, scopeFailure.reason());
            assertEquals(TransportFailureKind.PIN_MISMATCH, scopeFailure.failureKind());
            assertFalse(scopeFailure.fallbackAllowed());
            assertTrue(scopeFailure.isSecurityFailure());
        }
    }

    @Test
    @Timeout(30)
    void noListenerIsClassifiedUnavailableAndAllowsFallback() throws Exception {
        int silentPort;
        try (DatagramSocket silent = new DatagramSocket(0, LOOPBACK_V4)) {
            silentPort = silent.getLocalPort();
            QuicClientOptions options = QuicClientOptions.builder()
                    .connectTimeout(Duration.ofMillis(300))
                    .build();
            long started = System.nanoTime();
            QuicUnavailableException failure = assertThrows(QuicUnavailableException.class,
                    () -> QuicClientTransport.connect("127.0.0.1", silentPort, identity.pin(), options));
            long elapsedMs = (System.nanoTime() - started) / 1_000_000L;

            assertEquals(QuicTransportException.Category.UNAVAILABLE, failure.category());
            assertEquals(TransportFailureKind.QUIC_TIMEOUT, failure.failureKind());
            assertTrue(failure.fallbackAllowed());
            assertFalse(failure.isSecurityFailure());
            assertTrue(elapsedMs >= 200, "should have waited for the handshake timeout, elapsed=" + elapsedMs);
            assertTrue(elapsedMs < 8000, "handshake timeout took too long: " + elapsedMs);
            assertTrue(failure.getMessage().contains("unavailable"), failure.getMessage());
        }
    }

    @Test
    @Timeout(20)
    void closedUdpPortTimesOutAndIsNotForcedIntoAFalselyPreciseNoListenerKind() throws Exception {
        int closedPort;
        try (DatagramSocket probe = new DatagramSocket(0, LOOPBACK_V4)) {
            closedPort = probe.getLocalPort();
        }
        QuicClientOptions options = QuicClientOptions.builder()
                .connectTimeout(Duration.ofMillis(1500))
                .build();
        QuicUnavailableException failure = assertThrows(QuicUnavailableException.class,
                () -> QuicClientTransport.connect("127.0.0.1", closedPort, identity.pin(), options));
        System.out.println("[transport-test] closed-port failure kind=" + failure.failureKind()
                + " message=" + failure.getMessage());
        // On Windows the closed loopback UDP port did not surface an ICMP/ConnectionRefused diagnostic;
        // agent15 reported only handshake timeout. Per Phase4B rule we keep the broader QUIC_TIMEOUT
        // classification instead of forcing NO_QUIC_LISTENER (fallback remains allowed either way).
        assertTrue(failure.failureKind() == TransportFailureKind.QUIC_TIMEOUT
                        || failure.failureKind() == TransportFailureKind.NO_QUIC_LISTENER
                        || failure.failureKind() == TransportFailureKind.NETWORK_UNAVAILABLE,
                "closed-port must stay in a broad availability kind: " + failure.failureKind());
        assertTrue(failure.fallbackAllowed());
        assertFalse(failure.isSecurityFailure());
    }

    @Test
    @Timeout(30)
    void alpnMismatchIsUnavailableForFallbackPurposes() throws Exception {
        try (ServerHandle server = startServer("some-other-protocol/1", echoHandler())) {
            QuicClientOptions options = QuicClientOptions.builder()
                    .alpn(QuicServerTransport.DEFAULT_ALPN)
                    .connectTimeout(Duration.ofMillis(500))
                    .build();
            QuicUnavailableException failure = assertThrows(QuicUnavailableException.class,
                    () -> QuicClientTransport.connect("127.0.0.1", server.port(), identity.pin(), options));
            System.out.println("[transport-test] ALPN-mismatch kind=" + failure.failureKind()
                    + " message=" + failure.getMessage() + " cause=" + failure.getCause());
            assertEquals(QuicTransportException.Category.UNAVAILABLE, failure.category());
            // agent15 surfaces this server-side ALPN rejection as either handshake timeout or a generic
            // connection-refused/closed transport error (never ALPN text on this stack). Both are broad
            // fallback-allowed classes; do not force a falsely precise ALPN/no-listener classification.
            assertTrue(failure.failureKind() == TransportFailureKind.QUIC_TIMEOUT
                            || failure.failureKind() == TransportFailureKind.NO_QUIC_LISTENER,
                    "unexpected ALPN-mismatch failure kind: " + failure.failureKind());
            assertTrue(failure.fallbackAllowed());
        }
    }

    @Test
    @Timeout(30)
    void closeStopsSessionAndServerAndReleasesUdpPort() throws Exception {
        ServerHandle server = startServer(QuicServerTransport.DEFAULT_ALPN, echoHandler());
        int port = server.port();
        QuicClientSession session = QuicClientTransport.connect("localhost", port, identity.pin());
        try {
            assertTrue(session.isOpen());
            byte[] small = "before close".getBytes();
            assertArrayEquals(small, exchange(session, small));
            session.close();
            assertFalse(session.isOpen());
            server.close();
            assertTrue(server.transport().isClosed());
            server.close(); // idempotent
            server.executor().shutdownNow();

            try (DatagramSocket rebound = new DatagramSocket(new InetSocketAddress(LOOPBACK_V4, port))) {
                assertTrue(rebound.isBound());
            }

            QuicClientOptions options = QuicClientOptions.builder()
                    .connectTimeout(Duration.ofMillis(300))
                    .build();
            QuicUnavailableException failure = assertThrows(QuicUnavailableException.class,
                    () -> QuicClientTransport.connect("localhost", port, identity.pin(), options));
            assertTrue(failure.fallbackAllowed());
        } finally {
            session.close();
            server.close();
            server.executor().shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void repeatedNormalSessionOpenCloseCyclesRemainUsable() throws Exception {
        try (ServerHandle server = startServer(QuicServerTransport.DEFAULT_ALPN, echoHandler())) {
            for (int cycle = 0; cycle < 16; cycle++) {
                byte[] payload = ("short-session-cycle-" + cycle).getBytes();
                try (QuicClientSession session = QuicClientTransport.connect(
                        "127.0.0.1", server.port(), identity.pin())) {
                    assertTrue(session.isOpen());
                    assertArrayEquals(payload, exchange(session, payload));
                }
            }
            // A final request after all short sessions closed must still succeed on the same server.
            try (QuicClientSession last = QuicClientTransport.connect("127.0.0.1", server.port(), identity.pin())) {
                byte[] payload = "after-short-cycles".getBytes();
                assertArrayEquals(payload, exchange(last, payload));
            }
        }
    }

    @Test
    @Timeout(30)
    void serverForcedCloseWhileSessionActiveClosesClientSessionWithoutHang() throws Exception {
        ServerHandle server = startServer(QuicServerTransport.DEFAULT_ALPN, echoHandler());
        QuicClientSession session = QuicClientTransport.connect("127.0.0.1", server.port(), identity.pin());
        try {
            assertTrue(session.isOpen());
            byte[] before = "before forced server close".getBytes();
            assertArrayEquals(before, exchange(session, before));
            server.close(); // close transport and executor while the client session is still active
            assertTrue(server.transport().isClosed());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (session.isOpen() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertFalse(session.isOpen(), "forced server close must eventually close the active client session");
        } finally {
            session.close();
            server.close();
        }
    }

    @Test
    @Timeout(30)
    void unsupportedUnidirectionalStreamIsRefusedByTheTransportLimit() throws Exception {
        // Server advertises zero unidirectional stream credits and also has a direction check in
        // acceptPeerInitiatedStream. createStream(false) must therefore never reach the handler.
        int[] handlerCalls = new int[1];
        try (ServerHandle server = startServer(QuicServerTransport.DEFAULT_ALPN, stream -> handlerCalls[0]++);
             QuicClientSession session = QuicClientTransport.connect("localhost", server.port(), identity.pin())) {
            ExecutorService one = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "uni-stream-probe");
                t.setDaemon(true);
                return t;
            });
            try {
                Future<?> uni = one.submit(() -> {
                    var stream = session.connection().createStream(false);
                    stream.getOutputStream().write('x');
                    stream.getOutputStream().flush();
                    return null;
                });
                try {
                    uni.get(300, TimeUnit.MILLISECONDS);
                    // If it ever gets a stream (e.g. limits change), the direction check must still reject it.
                    Thread.sleep(200);
                } catch (java.util.concurrent.TimeoutException expected) {
                    // Zero stream credits: Kwik blocks createStream before a stream can even be opened.
                    uni.cancel(true);
                }
                Thread.sleep(200);
                assertEquals(0, handlerCalls[0], "a unidirectional stream must never reach the bidirectional handler");
            } finally {
                one.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(45)
    void concurrentMalformedStreamsAndResetsDoNotKillServerAndValidConnectionStillWorks() throws Exception {
        int hostileSessions = 8;
        CountDownLatch rejected = new CountDownLatch(hostileSessions);
        AtomicInteger observed = new AtomicInteger();
        Consumer<QuicStream> frameHandler = stream -> {
            try {
                FrameInputStream in = new FrameInputStream(stream.getInputStream(), ProtocolLimits.PACKET_TRANSPORT);
                Frame frame = in.readFrame();
                if (frame != null) {
                    OutputStream out = stream.getOutputStream();
                    out.write(FrameCodec.encode(frame, ProtocolLimits.PACKET_TRANSPORT));
                    out.close();
                }
            } catch (IOException malformedOrReset) {
                observed.incrementAndGet();
                rejected.countDown();
            }
        };
        try (ServerHandle server = startServer(QuicServerTransport.DEFAULT_ALPN, frameHandler)) {
            ExecutorService clients = Executors.newFixedThreadPool(4);
            try {
                List<Future<?>> tasks = new ArrayList<>();
                for (int i = 0; i < hostileSessions; i++) {
                    tasks.add(clients.submit(() -> {
                        try (QuicClientSession bad = QuicClientTransport.connect(
                                "127.0.0.1", server.port(), identity.pin())) {
                            OutputStream out = bad.stream().getOutputStream();
                            // Malformed fixed header magic; then abrupt send reset for the same stream.
                            out.write(new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
                            out.flush();
                            // Give the server handler a chance to accept/read the stream before the reset races it;
                            // otherwise Kwik can discard a reset-before-accept stream without invoking the handler.
                            Thread.sleep(200);
                            bad.stream().resetStream(42L);
                        } catch (IOException resetOrClose) {
                            // A reset/close may race with the server; the server-side handler count is authoritative.
                        }
                        return null;
                    }));
                }
                for (Future<?> task : tasks) {
                    task.get(20, TimeUnit.SECONDS);
                }
            } finally {
                clients.shutdownNow();
            }
            assertTrue(rejected.await(10, TimeUnit.SECONDS),
                    "server must observe a format/read failure for every hostile stream; observed=" + observed.get());
            assertEquals(hostileSessions, observed.get());
            // The same server must still serve a valid Frame after the hostile concurrent connections.
            try (QuicClientSession good = QuicClientTransport.connect("127.0.0.1", server.port(), identity.pin())) {
                Frame probe = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.CONTROL, 0,
                        2L, 0L, 0x01, new byte[]{0x01});
                OutputStream out = good.stream().getOutputStream();
                out.write(FrameCodec.encode(probe, ProtocolLimits.PACKET_TRANSPORT));
                out.flush();
                FrameInputStream in = new FrameInputStream(good.stream().getInputStream(), ProtocolLimits.PACKET_TRANSPORT);
                Frame echoed = in.readFrame();
                assertNotNull(echoed);
                assertEquals(2L, echoed.sequence());
                assertArrayEquals(probe.payload(), echoed.payload());
            }
        }
    }

    private static Consumer<QuicStream> echoHandler() {
        return stream -> {
            try {
                InputStream in = stream.getInputStream();
                OutputStream out = stream.getOutputStream();
                byte[] buffer = new byte[32 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
                out.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }

    private static byte[] exchange(QuicClientSession session, byte[] payload) throws Exception {
        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            Future<?> writer = io.submit(() -> {
                OutputStream out = session.stream().getOutputStream();
                for (int offset = 0; offset < payload.length; offset += 16 * 1024) {
                    out.write(payload, offset, Math.min(16 * 1024, payload.length - offset));
                }
                out.close();
                return null;
            });
            Future<byte[]> reader = io.submit(() -> session.stream().getInputStream().readAllBytes());
            try {
                writer.get(20, TimeUnit.SECONDS);
                return reader.get(20, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof Exception exception) {
                    throw exception;
                }
                throw e;
            }
        } finally {
            io.shutdownNow();
        }
    }

    private static ServerHandle startServer(String alpn, Consumer<QuicStream> handler) throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "transport-test-stream-handler");
            thread.setDaemon(true);
            return thread;
        });
        QuicServerTransport transport = QuicServerTransport.builder()
                .port(0)
                .bindAddress(LOOPBACK_V4)
                .alpn(alpn)
                .keyMaterial(identity)
                .executor(executor)
                .streamHandler(handler)
                .handshakeTimeout(Duration.ofSeconds(3))
                .idleTimeout(Duration.ofSeconds(15))
                .start();
        return new ServerHandle(transport, executor);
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
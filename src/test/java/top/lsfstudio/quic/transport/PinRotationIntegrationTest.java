package top.lsfstudio.quic.transport;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import top.lsfstudio.quic.connection.QuicConnectionNegotiator;
import top.lsfstudio.quic.connection.TransportMode;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.stream.LsfServerStreamGroup;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 4E real loopback integration tests over Kwik UDP sockets. They prove that the
 * bounded current-plus-previous policy is wired through the raw tunnel, the packet-aware
 * negotiator and the multi-stream connect path, that the two-pin rotation flow works
 * against real handshakes, and that PIN_MISMATCH / PREVIOUS_PIN_EXPIRED / scope failures
 * are security failures which never allow TCP fallback.
 */
class PinRotationIntegrationTest {

    private static final InetAddress LOOPBACK;

    static {
        try {
            LOOPBACK = InetAddress.getByName("127.0.0.1");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static QuicTls.KeyMaterial oldIdentity;
    private static QuicTls.KeyMaterial newIdentity;
    private static QuicTls.KeyMaterial rogueIdentity;

    @BeforeAll
    static void generateIdentities() throws Exception {
        oldIdentity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(30));
        newIdentity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(30));
        rogueIdentity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(30));
    }

    @Test
    @Timeout(60)
    void rotationPolicyAcceptsActivePreviousRejectsUnknownAndExpiredAndStaysUsable() throws Exception {
        Instant until = Instant.now().plus(Duration.ofHours(1));
        PinRotationPolicy active = PinRotationPolicy.of(newIdentity.pin(), oldIdentity.pin(), until);
        try (ServerHandle oldServer = startServer(oldIdentity, echoHandler());
             ServerHandle rogueServer = startServer(rogueIdentity, echoHandler())) {
            try (QuicClientSession viaPrevious = QuicClientTransport.connect(
                    "127.0.0.1", oldServer.port(), active, fastOptions())) {
                assertTrue(viaPrevious.isOpen());
                echoRoundTrip(viaPrevious, "old-cert-via-active-previous-pin");
            }
            // Legacy single-pin policy remains current-only and still connects.
            try (QuicClientSession viaCurrent = QuicClientTransport.connect(
                    "127.0.0.1", oldServer.port(), PinRotationPolicy.currentOnly(oldIdentity.pin()), fastOptions())) {
                assertTrue(viaCurrent.isOpen());
                echoRoundTrip(viaCurrent, "old-cert-as-current-pin");
            }

            QuicSecurityException mismatch = assertThrows(QuicSecurityException.class,
                    () -> QuicClientTransport.connect("127.0.0.1", rogueServer.port(), active, fastOptions()));
            assertEquals(SecurityFailureReason.PIN_MISMATCH, mismatch.reason());
            assertEquals(TransportFailureKind.PIN_MISMATCH, mismatch.failureKind());
            assertEquals(QuicTransportException.Category.SECURITY, mismatch.category());
            assertTrue(mismatch.isSecurityFailure());
            assertFalse(mismatch.fallbackAllowed(), "unknown certificate must never fall back to TCP");

            // A policy bound to another logical endpoint (or with a previous pin bound elsewhere)
            // is rejected as a whole before any handshake, as a non-fallback security failure.
            PinRotationPolicy wrongScope = PinRotationPolicy.of(
                    CertificatePin.forEndpoint("other.example", 25565, newIdentity.pin().hex()),
                    CertificatePin.forEndpoint("other.example", 25565, oldIdentity.pin().hex()), until);
            QuicSecurityException scopeFailure = assertThrows(QuicSecurityException.class,
                    () -> QuicClientTransport.connect("127.0.0.1", oldServer.port(), wrongScope, fastOptions()));
            assertEquals(SecurityFailureReason.PIN_SCOPE_MISMATCH, scopeFailure.reason());
            assertFalse(scopeFailure.fallbackAllowed());
            PinRotationPolicy partiallyScoped = PinRotationPolicy.of(
                    CertificatePin.forEndpoint("127.0.0.1", oldServer.port(), newIdentity.pin().hex()),
                    CertificatePin.forEndpoint("elsewhere.example", oldServer.port(), oldIdentity.pin().hex()), until);
            QuicSecurityException partialScope = assertThrows(QuicSecurityException.class,
                    () -> QuicClientTransport.connect("127.0.0.1", oldServer.port(), partiallyScoped, fastOptions()));
            assertEquals(SecurityFailureReason.PIN_SCOPE_MISMATCH, partialScope.reason());
            assertFalse(partialScope.fallbackAllowed());

            PinRotationPolicy expired = PinRotationPolicy.of(newIdentity.pin(), oldIdentity.pin(),
                    Instant.now().minusSeconds(5));
            QuicSecurityException expiredFailure = assertThrows(QuicSecurityException.class,
                    () -> QuicClientTransport.connect("127.0.0.1", oldServer.port(), expired, fastOptions()));
            assertEquals(SecurityFailureReason.PREVIOUS_PIN_EXPIRED, expiredFailure.reason());
            assertEquals(TransportFailureKind.PIN_MISMATCH, expiredFailure.failureKind());
            assertEquals(QuicTransportException.Category.SECURITY, expiredFailure.category());
            assertTrue(expiredFailure.isSecurityFailure());
            assertFalse(expiredFailure.fallbackAllowed(), "an expired previous pin must never fall back to TCP");
            assertTrue(expiredFailure.getMessage().contains("expired"), expiredFailure.getMessage());

            // Rejections are stateless: the same server and the same live policy still work.
            try (QuicClientSession retry = QuicClientTransport.connect(
                    "127.0.0.1", oldServer.port(), active, fastOptions())) {
                assertTrue(retry.isOpen());
                echoRoundTrip(retry, "after-rejected-attempts");
            }
        }
    }

    @Test
    @Timeout(60)
    void plannedRotationMovesServerFromPreviousCertToCurrentCertWithOneClientConfig() throws Exception {
        Instant until = Instant.now().plus(Duration.ofHours(1));
        PinRotationPolicy rotationPolicy = PinRotationPolicy.of(newIdentity.pin(), oldIdentity.pin(), until);
        try (ServerHandle oldServer = startServer(oldIdentity, echoHandler())) {
            // Step 1: clients that already have (current=new, previous=old) still connect to the old cert.
            try (QuicClientSession session = QuicClientTransport.connect(
                    "127.0.0.1", oldServer.port(), rotationPolicy, fastOptions())) {
                assertTrue(session.isOpen());
                echoRoundTrip(session, "before-server-switch");
            }
            // Old clients whose only pin is the old certificate also still connect before the switch.
            try (QuicClientSession oldClient = QuicClientTransport.connect(
                    "127.0.0.1", oldServer.port(), oldIdentity.pin(), fastOptions())) {
                assertTrue(oldClient.isOpen());
                echoRoundTrip(oldClient, "old-client-before-switch");
            }
        }
        try (ServerHandle newServer = startServer(newIdentity, echoHandler())) {
            // Step 2: the server now presents the new certificate; the same updated config connects via current.
            try (QuicClientSession session = QuicClientTransport.connect(
                    "127.0.0.1", newServer.port(), rotationPolicy, fastOptions())) {
                assertTrue(session.isOpen());
                echoRoundTrip(session, "after-server-switch");
            }
            // A client that never learned the new pin fails closed: explicit PIN_MISMATCH, no TCP fallback.
            QuicSecurityException oldClient = assertThrows(QuicSecurityException.class,
                    () -> QuicClientTransport.connect("127.0.0.1", newServer.port(),
                            PinRotationPolicy.currentOnly(oldIdentity.pin()), fastOptions()));
            assertEquals(SecurityFailureReason.PIN_MISMATCH, oldClient.reason());
            assertFalse(oldClient.fallbackAllowed());
            assertTrue(oldClient.getMessage().contains("out-of-band"), oldClient.getMessage());

            // Step 3: after the previous window closes the old pin is dead, but the current pin keeps working.
            PinRotationPolicy expiredRotation = PinRotationPolicy.of(newIdentity.pin(), oldIdentity.pin(),
                    Instant.now().minusSeconds(5));
            try (QuicClientSession afterWindow = QuicClientTransport.connect(
                    "127.0.0.1", newServer.port(), expiredRotation, fastOptions())) {
                assertTrue(afterWindow.isOpen());
                echoRoundTrip(afterWindow, "current-pin-after-previous-window");
            }
        }
    }

    @Test
    @Timeout(60)
    void certificateFromAnUnauthenticatedConnectionCannotTeachOrReplacePins() throws Exception {
        List<String> config = new ArrayList<>(List.of("127.0.0.1:25565=" + oldIdentity.pin().hex()));
        ServerPinResolver.Resolution before = ServerPinResolver.resolveForEndpoint(config, "127.0.0.1", 25565);
        assertTrue(before.hasPolicy());
        assertTrue(before.policy().previousPin().isEmpty());
        PinRotationPolicy legacyPolicy = PinRotationPolicy.currentOnly(oldIdentity.pin());

        try (ServerHandle oldServer = startServer(oldIdentity, echoHandler());
             ServerHandle rogueServer = startServer(rogueIdentity, echoHandler())) {
            // A server presenting an unknown (but cryptographically valid) certificate is rejected every time.
            for (int attempt = 0; attempt < 2; attempt++) {
                QuicSecurityException rejected = assertThrows(QuicSecurityException.class,
                        () -> QuicClientTransport.connect("127.0.0.1", rogueServer.port(), legacyPolicy, fastOptions()));
                assertEquals(SecurityFailureReason.PIN_MISMATCH, rejected.reason());
                assertFalse(rejected.fallbackAllowed());
            }
            // The policy value and the local-config resolution are unchanged by the failed handshakes:
            // the new certificate's fingerprint was not learned as a current pin or a previous pin.
            assertEquals(oldIdentity.pin().hex(), legacyPolicy.currentPin().hex());
            assertTrue(legacyPolicy.previousPin().isEmpty());
            assertFalse(legacyPolicy.currentPin().matches(rogueIdentity.certificate()));
            ServerPinResolver.Resolution after = ServerPinResolver.resolveForEndpoint(config, "127.0.0.1", 25565);
            assertEquals(before, after);
            assertEquals(oldIdentity.pin().hex(), after.policy().currentPin().hex());

            // The same fully configured client-side trust only changes after an out-of-band local edit.
            try (QuicClientSession stillOld = QuicClientTransport.connect(
                    "127.0.0.1", oldServer.port(), legacyPolicy, fastOptions())) {
                assertTrue(stillOld.isOpen());
                echoRoundTrip(stillOld, "old-server-still-trusted");
            }
            // Sanity check that the rogue server itself is reachable only when its pin is explicitly configured.
            try (QuicClientSession explicit = QuicClientTransport.connect(
                    "127.0.0.1", rogueServer.port(), rogueIdentity.pin(), fastOptions())) {
                assertTrue(explicit.isOpen());
                echoRoundTrip(explicit, "explicit-new-pin");
            }
        }
    }

    @Test
    @Timeout(60)
    void packetAwareNegotiatorCarriesBoundRotationPolicyAndKeepsExpiryFailuresNonFallback() throws Exception {
        Instant until = Instant.now().plus(Duration.ofHours(1));
        String currentSpec = "play.example.test:25565=" + newIdentity.pin().hex();
        String previousSpec = "play.example.test:25565=" + oldIdentity.pin().hex() + ";previous_until=" + until;
        ServerPinResolver.Resolution live = ServerPinResolver.resolveForEndpoint(
                List.of(currentSpec, previousSpec), "play.example.test", 25565);
        assertTrue(live.hasPolicy());
        assertTrue(live.warnings().isEmpty(), live.warnings().toString());

        try (ServerHandle server = startPacketAwareServer(oldIdentity)) {
            QuicConnectionNegotiator.Negotiated negotiated = QuicConnectionNegotiator.negotiatePacketV2(
                    "play.example.test", 25565, "127.0.0.1", server.port(), live.policy(),
                    Duration.ofSeconds(3), Duration.ofSeconds(10), ProtocolLimits.DEFAULT);
            try {
                assertTrue(negotiated.context().isActive());
                assertEquals(TransportMode.QUIC_PACKET_V2, negotiated.context().mode());
                assertTrue(negotiated.session().isOpen());
            } finally {
                negotiated.close();
            }

            String expiredSpec = "play.example.test:25565=" + oldIdentity.pin().hex()
                    + ";previous_until=" + Instant.now().minusSeconds(10);
            ServerPinResolver.Resolution expired = ServerPinResolver.resolveForEndpoint(
                    List.of(currentSpec, expiredSpec), "play.example.test", 25565);
            assertTrue(expired.hasPolicy());
            QuicSecurityException expiredFailure = assertThrows(QuicSecurityException.class,
                    () -> QuicConnectionNegotiator.negotiatePacketV2(
                            "play.example.test", 25565, "127.0.0.1", server.port(), expired.policy(),
                            Duration.ofSeconds(2), Duration.ofSeconds(10), ProtocolLimits.DEFAULT));
            assertEquals(SecurityFailureReason.PREVIOUS_PIN_EXPIRED, expiredFailure.reason());
            assertEquals(TransportFailureKind.PIN_MISMATCH, expiredFailure.failureKind());
            assertEquals(QuicTransportException.Category.SECURITY, expiredFailure.category());
            assertFalse(expiredFailure.fallbackAllowed());

            ServerPinResolver.Resolution wrongScope = ServerPinResolver.resolveForEndpoint(
                    List.of("other.example.test:25565=" + oldIdentity.pin().hex()), "other.example.test", 25565);
            assertTrue(wrongScope.hasPolicy());
            QuicSecurityException scopeFailure = assertThrows(QuicSecurityException.class,
                    () -> QuicConnectionNegotiator.negotiatePacketV2(
                            "play.example.test", 25565, "127.0.0.1", server.port(), wrongScope.policy(),
                            Duration.ofSeconds(2), Duration.ofSeconds(10), ProtocolLimits.DEFAULT));
            assertEquals(SecurityFailureReason.PIN_SCOPE_MISMATCH, scopeFailure.reason());
            assertFalse(scopeFailure.fallbackAllowed());
        }
    }

    @Test
    @Timeout(60)
    void multiStreamConnectUsesRotationPolicyForActivePreviousAndRejectsExpiredPrevious() throws Exception {
        Map<QuicConnection, LsfServerStreamGroup> groups = new ConcurrentHashMap<>();
        Instant until = Instant.now().plus(Duration.ofHours(1));
        PinRotationPolicy live = PinRotationPolicy.of(newIdentity.pin(), oldIdentity.pin(), until);
        PinRotationPolicy expired = PinRotationPolicy.of(newIdentity.pin(), oldIdentity.pin(),
                Instant.now().minusSeconds(10));
        QuicClientOptions options = QuicClientOptions.builder()
                .alpn(QuicProtocol.ALPN_MULTI_STREAM_V2)
                .connectTimeout(Duration.ofSeconds(3))
                .idleTimeout(Duration.ofSeconds(20))
                .build();
        try (ServerHandle server = startMultiStreamServer(oldIdentity, groups)) {
            QuicMultiStreamSession session = QuicClientTransport.connectMultiStream(
                    "localhost", server.port(), live, options, ProtocolLimits.PACKET_TRANSPORT, Duration.ofSeconds(10));
            try {
                assertTrue(session.isOpen());
                assertTrue(session.manager().isReady(), "five StreamInit handshakes must complete via the active previous pin");
                assertEquals(5, session.streams().size());
            } finally {
                session.close();
            }
            QuicSecurityException failure = assertThrows(QuicSecurityException.class,
                    () -> QuicClientTransport.connectMultiStream(
                            "localhost", server.port(), expired, options, ProtocolLimits.PACKET_TRANSPORT, Duration.ofSeconds(10)));
            assertEquals(SecurityFailureReason.PREVIOUS_PIN_EXPIRED, failure.reason());
            assertEquals(TransportFailureKind.PIN_MISMATCH, failure.failureKind());
            assertEquals(QuicTransportException.Category.SECURITY, failure.category());
            assertFalse(failure.fallbackAllowed());
        } finally {
            for (LsfServerStreamGroup group : groups.values()) {
                group.close();
            }
        }
    }

    private static QuicClientOptions fastOptions() {
        return QuicClientOptions.builder()
                .connectTimeout(Duration.ofSeconds(3))
                .idleTimeout(Duration.ofSeconds(15))
                .build();
    }

    private static void echoRoundTrip(QuicClientSession session, String text) throws Exception {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            Future<?> writer = io.submit(() -> {
                try {
                    session.stream().getOutputStream().write(payload);
                    session.stream().getOutputStream().close();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return null;
            });
            byte[] echoed = session.stream().getInputStream().readAllBytes();
            writer.get(10, TimeUnit.SECONDS);
            assertArrayEquals(payload, echoed);
        } finally {
            io.shutdownNow();
        }
    }

    private static Consumer<QuicStream> echoHandler() {
        return stream -> {
            try {
                byte[] buffer = new byte[4096];
                int read;
                while ((read = stream.getInputStream().read(buffer)) != -1) {
                    stream.getOutputStream().write(buffer, 0, read);
                }
                stream.getOutputStream().close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }

    private static ExecutorService newExecutor() {
        return Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "pin-rotation-test-stream-handler");
            thread.setDaemon(true);
            return thread;
        });
    }

    private static ServerHandle startServer(QuicTls.KeyMaterial identity, Consumer<QuicStream> handler) throws Exception {
        ExecutorService executor = newExecutor();
        QuicServerTransport transport = QuicServerTransport.builder()
                .port(0)
                .bindAddress(LOOPBACK)
                .alpn(QuicServerTransport.DEFAULT_ALPN)
                .keyMaterial(identity)
                .executor(executor)
                .streamHandler(handler)
                .handshakeTimeout(Duration.ofSeconds(3))
                .idleTimeout(Duration.ofSeconds(15))
                .start();
        return new ServerHandle(transport, executor);
    }

    private static ServerHandle startPacketAwareServer(QuicTls.KeyMaterial identity) throws Exception {
        ExecutorService executor = newExecutor();
        QuicServerTransport transport = QuicServerTransport.builder()
                .port(0)
                .bindAddress(LOOPBACK)
                .alpn(QuicProtocol.ALPN)
                .keyMaterial(identity)
                .executor(executor)
                .streamHandler(stream -> { })
                .additionalProtocol(QuicProtocol.ALPN_PACKET_V2, stream -> { })
                .handshakeTimeout(Duration.ofSeconds(3))
                .idleTimeout(Duration.ofSeconds(15))
                .start();
        return new ServerHandle(transport, executor);
    }

    private static ServerHandle startMultiStreamServer(QuicTls.KeyMaterial identity,
                                                       Map<QuicConnection, LsfServerStreamGroup> groups) throws Exception {
        ExecutorService executor = newExecutor();
        QuicServerTransport transport = QuicServerTransport.builder()
                .port(0)
                .bindAddress(LOOPBACK)
                .alpn(QuicServerTransport.DEFAULT_ALPN)
                .keyMaterial(identity)
                .executor(executor)
                .streamHandler(stream -> { })
                .additionalProtocol(QuicProtocol.ALPN_MULTI_STREAM_V2, new QuicServerTransport.ConnectionStreamHandler() {
                    @Override
                    public void accept(QuicConnection connection, QuicStream stream) {
                        groups.computeIfAbsent(connection,
                                c -> new LsfServerStreamGroup(c, ProtocolLimits.PACKET_TRANSPORT)).acceptStream(stream);
                    }

                    @Override
                    public void onConnectionClosed(QuicConnection connection) {
                        // Cleaned up explicitly in the test's finally block.
                    }
                })
                .maxBidirectionalStreams(8)
                .maxTotalBidirectionalStreams(8)
                .handshakeTimeout(Duration.ofSeconds(3))
                .idleTimeout(Duration.ofSeconds(20))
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

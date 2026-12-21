package top.lsfstudio.quic.client;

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
import top.lsfstudio.quic.transport.PinRotationPolicy;
import top.lsfstudio.quic.transport.QuicClientOptions;
import top.lsfstudio.quic.transport.QuicClientSession;
import top.lsfstudio.quic.transport.QuicSecurityException;
import top.lsfstudio.quic.transport.QuicServerTransport;
import top.lsfstudio.quic.transport.QuicTls;
import top.lsfstudio.quic.transport.SecurityFailureReason;
import top.lsfstudio.quic.transport.ServerPinResolver;

import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 4E review follow-up (task-28): NeoForge-independent tests of the bridge's pin
 * routing seams. {@code selectPin} is the pure fail-closed decision used before dialing;
 * the three package-private helpers are the exact calls the bridge makes for the raw
 * tunnel, packet-aware preflight and multi-stream preflight paths. Real loopback
 * handshakes prove the previous pin AND its expiry reach all three paths (a regression
 * back to the legacy single-CertificatePin overload would fail these tests).
 */
class QuicClientBridgePinRoutingTest {

    private static final String HEX_A = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";
    private static final String HEX_B = "b1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";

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
    void selectPinFailsClosedForOnlyPreviousOrMalformedCurrentButPreservesUnconfiguredPlainTcp() {
        String endpoint = "play.example.com:25565";

        QuicClientBridge.PinSelection unconfigured = QuicClientBridge.selectPin(List.of(), "play.example.com", 25565, true);
        assertEquals(QuicClientBridge.PinAction.USE_PLAIN_TCP_UNCONFIGURED, unconfigured.action());
        assertNull(unconfigured.policy());
        assertNull(unconfigured.problem());
        assertTrue(unconfigured.warnings().isEmpty());
        assertEquals(QuicClientBridge.PinAction.REFUSE_UNCONFIGURED_NO_FALLBACK,
                QuicClientBridge.selectPin(List.of(), "play.example.com", 25565, false).action());
        assertEquals(QuicClientBridge.PinAction.USE_PLAIN_TCP_UNCONFIGURED,
                QuicClientBridge.selectPin(List.of("other.example.com:25565=" + HEX_A), "play.example.com", 25565, true).action());

        // Only a previous pin: pin configuration exists for this endpoint but no usable current pin.
        QuicClientBridge.PinSelection onlyPrevious = QuicClientBridge.selectPin(List.of(
                endpoint + "=" + HEX_B + ";previous_until=2027-01-15T00:00:00Z"), "play.example.com", 25565, true);
        assertEquals(QuicClientBridge.PinAction.REFUSE_MISCONFIGURED, onlyPrevious.action(),
                "fallback_tcp=true must not turn a previous-only endpoint config into plaintext TCP");
        assertNull(onlyPrevious.policy());
        assertNotNull(onlyPrevious.problem());
        assertTrue(onlyPrevious.problem().contains("no usable current pin"), onlyPrevious.problem());
        assertTrue(onlyPrevious.warnings().stream().anyMatch(w -> w.contains("without a current pin")));

        // Malformed current entries for this endpoint also fail closed (bad hex and unknown attribute).
        QuicClientBridge.PinSelection badFingerprint = QuicClientBridge.selectPin(
                List.of(endpoint + "=" + "zz".repeat(32)), "play.example.com", 25565, true);
        assertEquals(QuicClientBridge.PinAction.REFUSE_MISCONFIGURED, badFingerprint.action());
        assertNotNull(badFingerprint.problem());
        assertTrue(badFingerprint.problem().contains("malformed pin entry"), badFingerprint.problem());
        QuicClientBridge.PinSelection badAttribute = QuicClientBridge.selectPin(
                List.of(endpoint + "=" + HEX_A + ";expires=2027-01-15T00:00:00Z"), "play.example.com", 25565, true);
        assertEquals(QuicClientBridge.PinAction.REFUSE_MISCONFIGURED, badAttribute.action(),
                "a misspelled rotation attribute must not downgrade to plaintext TCP");

        // Malformed / un-attributable entries for other endpoints must not poison a legitimate endpoint.
        assertEquals(QuicClientBridge.PinAction.USE_PLAIN_TCP_UNCONFIGURED,
                QuicClientBridge.selectPin(List.of("other.example.com:25565=" + "zz".repeat(32)),
                        "play.example.com", 25565, true).action());
        assertEquals(QuicClientBridge.PinAction.USE_PLAIN_TCP_UNCONFIGURED,
                QuicClientBridge.selectPin(List.of("not a pin spec", "zz".repeat(32)),
                        "play.example.com", 25565, true).action());

        // Valid legacy single pin and current+previous configs dial pinned QUIC.
        QuicClientBridge.PinSelection legacy = QuicClientBridge.selectPin(
                List.of(endpoint + "=" + HEX_A), "play.example.com", 25565, true);
        assertEquals(QuicClientBridge.PinAction.DIAL_PINNED_QUIC, legacy.action());
        assertNotNull(legacy.policy());
        assertEquals(HEX_A, legacy.policy().currentPin().hex());
        assertTrue(legacy.policy().previousPin().isEmpty());
        QuicClientBridge.PinSelection rotation = QuicClientBridge.selectPin(List.of(
                endpoint + "=" + HEX_A,
                endpoint + "=" + HEX_B + ";previous_until=2027-01-15T00:00:00Z"),
                "play.example.com", 25565, false);
        assertEquals(QuicClientBridge.PinAction.DIAL_PINNED_QUIC, rotation.action());
        assertNotNull(rotation.policy());
        assertEquals(HEX_B, rotation.policy().previousPin().orElseThrow().hex());

        // With a usable current pin, an extra malformed entry for the same endpoint is warning-only.
        QuicClientBridge.PinSelection currentPlusMalformed = QuicClientBridge.selectPin(List.of(
                endpoint + "=" + HEX_A, endpoint + "=" + "zz".repeat(32)), "play.example.com", 25565, true);
        assertEquals(QuicClientBridge.PinAction.DIAL_PINNED_QUIC, currentPlusMalformed.action());
        assertTrue(currentPlusMalformed.warnings().stream()
                .anyMatch(w -> w.contains("ignoring invalid client pin entry")));
    }

    @Test
    @Timeout(45)
    void bridgeTunnelSeamCarriesRotationPolicyOnRealHandshake() throws Exception {
        Instant until = Instant.now().plus(Duration.ofHours(1));
        PinRotationPolicy live = PinRotationPolicy.of(newIdentity.pin(), oldIdentity.pin(), until);
        PinRotationPolicy expired = PinRotationPolicy.of(newIdentity.pin(), oldIdentity.pin(),
                Instant.now().minusSeconds(10));
        try (ServerHandle oldServer = startServer(oldIdentity);
             ServerHandle rogueServer = startServer(rogueIdentity)) {
            try (QuicClientSession activePrevious = QuicClientBridge.connectQuicTunnel(
                    "127.0.0.1", oldServer.port(), live, fastOptions())) {
                assertTrue(activePrevious.isOpen());
                assertTrue(activePrevious.stream().isBidirectional());
            }
            QuicSecurityException expiredFailure = assertThrows(QuicSecurityException.class,
                    () -> QuicClientBridge.connectQuicTunnel("127.0.0.1", oldServer.port(), expired, fastOptions()));
            assertEquals(SecurityFailureReason.PREVIOUS_PIN_EXPIRED, expiredFailure.reason());
            assertFalse(expiredFailure.fallbackAllowed());
            QuicSecurityException mismatch = assertThrows(QuicSecurityException.class,
                    () -> QuicClientBridge.connectQuicTunnel("127.0.0.1", rogueServer.port(), live, fastOptions()));
            assertEquals(SecurityFailureReason.PIN_MISMATCH, mismatch.reason());
            assertFalse(mismatch.fallbackAllowed());
        }
    }

    @Test
    @Timeout(45)
    void bridgePacketAwareSeamCarriesBoundRotationPolicy() throws Exception {
        Instant until = Instant.now().plus(Duration.ofHours(1));
        String currentSpec = "play.example.test:25565=" + newIdentity.pin().hex();
        String livePreviousSpec = "play.example.test:25565=" + oldIdentity.pin().hex() + ";previous_until=" + until;
        PinRotationPolicy liveBound = ServerPinResolver.resolveForEndpoint(
                List.of(currentSpec, livePreviousSpec), "play.example.test", 25565).policy();
        assertNotNull(liveBound);
        String expiredPreviousSpec = "play.example.test:25565=" + oldIdentity.pin().hex()
                + ";previous_until=" + Instant.now().minusSeconds(10);
        PinRotationPolicy expiredBound = ServerPinResolver.resolveForEndpoint(
                List.of(currentSpec, expiredPreviousSpec), "play.example.test", 25565).policy();
        assertNotNull(expiredBound);

        try (ServerHandle server = startPacketAwareServer(oldIdentity)) {
            QuicConnectionNegotiator.Negotiated negotiated = QuicClientBridge.negotiatePacketAware(
                    "play.example.test", 25565, "127.0.0.1", server.port(), liveBound,
                    Duration.ofSeconds(3), Duration.ofSeconds(10), ProtocolLimits.DEFAULT);
            try {
                assertTrue(negotiated.context().isActive());
                assertEquals(TransportMode.QUIC_PACKET_V2, negotiated.context().mode());
                assertTrue(negotiated.session().isOpen());
            } finally {
                negotiated.close();
            }
            QuicSecurityException failure = assertThrows(QuicSecurityException.class,
                    () -> QuicClientBridge.negotiatePacketAware(
                            "play.example.test", 25565, "127.0.0.1", server.port(), expiredBound,
                            Duration.ofSeconds(2), Duration.ofSeconds(10), ProtocolLimits.DEFAULT));
            assertEquals(SecurityFailureReason.PREVIOUS_PIN_EXPIRED, failure.reason());
            assertFalse(failure.fallbackAllowed());
        }
    }

    @Test
    @Timeout(60)
    void bridgeMultiStreamSeamCarriesRotationPolicy() throws Exception {
        Map<QuicConnection, LsfServerStreamGroup> groups = new ConcurrentHashMap<>();
        PinRotationPolicy live = PinRotationPolicy.of(newIdentity.pin(), oldIdentity.pin(),
                Instant.now().plus(Duration.ofHours(1)));
        PinRotationPolicy expired = PinRotationPolicy.of(newIdentity.pin(), oldIdentity.pin(),
                Instant.now().minusSeconds(10));
        try (ServerHandle server = startMultiStreamServer(oldIdentity, groups)) {
            QuicConnectionNegotiator.NegotiatedMulti negotiated = QuicClientBridge.negotiateMultiStream(
                    "localhost", server.port(), "127.0.0.1", server.port(), live,
                    Duration.ofSeconds(3), Duration.ofSeconds(10), ProtocolLimits.PACKET_TRANSPORT);
            try {
                assertTrue(negotiated.context().isActive());
                assertTrue(negotiated.session().isOpen());
                assertTrue(negotiated.session().manager().isReady(),
                        "all five StreamInit handshakes must complete via the active previous pin");
                assertEquals(5, negotiated.session().streams().size());
            } finally {
                negotiated.close();
            }
            QuicSecurityException failure = assertThrows(QuicSecurityException.class,
                    () -> QuicClientBridge.negotiateMultiStream(
                            "localhost", server.port(), "127.0.0.1", server.port(), expired,
                            Duration.ofSeconds(3), Duration.ofSeconds(10), ProtocolLimits.PACKET_TRANSPORT));
            assertEquals(SecurityFailureReason.PREVIOUS_PIN_EXPIRED, failure.reason());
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

    private static ExecutorService newExecutor() {
        return Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "bridge-pin-routing-test-handler");
            thread.setDaemon(true);
            return thread;
        });
    }

    private static ServerHandle startServer(QuicTls.KeyMaterial identity) throws Exception {
        ExecutorService executor = newExecutor();
        QuicServerTransport transport = QuicServerTransport.builder()
                .port(0)
                .bindAddress(LOOPBACK)
                .alpn(QuicServerTransport.DEFAULT_ALPN)
                .keyMaterial(identity)
                .executor(executor)
                .streamHandler(stream -> { })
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
        Consumer<QuicStream> v1Handler = stream -> { };
        QuicServerTransport transport = QuicServerTransport.builder()
                .port(0)
                .bindAddress(LOOPBACK)
                .alpn(QuicServerTransport.DEFAULT_ALPN)
                .keyMaterial(identity)
                .executor(executor)
                .streamHandler(v1Handler)
                .additionalProtocol(QuicProtocol.ALPN_MULTI_STREAM_V2, new QuicServerTransport.ConnectionStreamHandler() {
                    @Override
                    public void accept(QuicConnection connection, QuicStream stream) {
                        groups.computeIfAbsent(connection,
                                c -> new LsfServerStreamGroup(c, ProtocolLimits.PACKET_TRANSPORT)).acceptStream(stream);
                    }

                    @Override
                    public void onConnectionClosed(QuicConnection connection) {
                        // Groups are closed explicitly in the test's finally block.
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

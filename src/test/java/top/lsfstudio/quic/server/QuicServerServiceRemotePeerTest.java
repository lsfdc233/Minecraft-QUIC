package top.lsfstudio.quic.server;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import tech.kwik.core.server.ServerConnection;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.stream.LsfServerStreamGroup;
import top.lsfstudio.quic.transport.QuicClientOptions;
import top.lsfstudio.quic.transport.QuicClientSession;
import top.lsfstudio.quic.transport.QuicClientTransport;
import top.lsfstudio.quic.transport.QuicMultiStreamSession;
import top.lsfstudio.quic.transport.QuicServerTransport;
import top.lsfstudio.quic.transport.QuicTls;

import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 5D LSF-side endpoint capture: the only source is the initial UDP endpoint Kwik observed
 * for its ServerConnection. This is an observed transport endpoint, not an authenticated account
 * identity (Kwik accepts early data / 0-RTT by default). These tests cover the read-only context
 * field, fail-closed handling, real loopback Kwik handshakes for both packet-aware ALPNs, and the
 * boundary that an ordinary loopback TCP endpoint cannot claim another connection's endpoint.
 */
class QuicServerServiceRemotePeerTest {
    private static final String MIGRATION_PROPERTY = "tech.kwik.server.connection-migration.enabled";
    private static final InetAddress LOOPBACK;

    static {
        try {
            LOOPBACK = InetAddress.getByName("127.0.0.1");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static QuicTls.KeyMaterial identity;

    @BeforeAll
    static void generateIdentity() throws Exception {
        identity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(1));
    }

    @Test
    void returnsTheExactServerObservedPeerAndIgnoresOtherConnectionStrings() throws Exception {
        InetSocketAddress observed = new InetSocketAddress(InetAddress.getByName("203.0.113.9"), 54321);
        QuicConnection connection = fakeConnection(observed);
        InetSocketAddress captured = QuicServerService.initialRemoteAddress(connection);
        assertSame(observed, captured);
        assertEquals("203.0.113.9", captured.getAddress().getHostAddress());
        assertEquals(54321, captured.getPort());
        assertNotEquals("forged 198.51.100.77", captured.toString());
    }

    @Test
    void rejectsMissingServerEndpointAndDoesNotFallBackToOtherConnectionState() {
        assertThrows(IllegalStateException.class,
                () -> QuicServerService.initialRemoteAddress(proxy(QuicConnection.class)));
        assertThrows(IllegalStateException.class,
                () -> QuicServerService.initialRemoteAddress(fakeConnection(null)));
        assertThrows(IllegalStateException.class,
                () -> QuicServerService.initialRemoteAddress(fakeConnection(
                        InetSocketAddress.createUnresolved("peer.invalid", 54321))));
    }

    @Test
    @ResourceLock("kwik-connection-migration-property")
    void migrationPropertyFailsClosedBecauseInitialPeerMayNoLongerBeCurrent() throws Exception {
        String previous = System.getProperty(MIGRATION_PROPERTY);
        try {
            System.setProperty(MIGRATION_PROPERTY, "true");
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> QuicServerService.initialRemoteAddress(
                            fakeConnection(new InetSocketAddress("203.0.113.9", 54321))));
            assertTrue(failure.getMessage().contains("migration"), failure.getMessage());
        } finally {
            if (previous == null) {
                System.clearProperty(MIGRATION_PROPERTY);
            } else {
                System.setProperty(MIGRATION_PROPERTY, previous);
            }
        }
        // Restored default path still captures normally.
        InetSocketAddress observed = new InetSocketAddress("203.0.113.9", 54321);
        assertSame(observed, QuicServerService.initialRemoteAddress(fakeConnection(observed)));
    }

    @Test
    @Timeout(30)
    void realLoopbackPacketAwarePeerMatchesClientUdpEndpointAndIgnoresStreamPayload() throws Exception {
        ExecutorService executor = newWorkerExecutor();
        AtomicReference<InetSocketAddress> captured = new AtomicReference<>();
        AtomicReference<Throwable> captureFailure = new AtomicReference<>();
        AtomicReference<QuicConnection> capturedOwner = new AtomicReference<>();
        CountDownLatch accepted = new CountDownLatch(1);
        QuicServerTransport transport = null;
        QuicClientSession session = null;
        try {
            transport = QuicServerTransport.builder()
                    .port(0)
                    .bindAddress(LOOPBACK)
                    .alpn("p5d-peer-test-primary/1")
                    .keyMaterial(identity)
                    .executor(executor)
                    .streamHandler(stream -> { })
                    .additionalProtocol(QuicProtocol.ALPN_PACKET_V2, new QuicServerTransport.ConnectionStreamHandler() {
                        @Override
                        public void accept(QuicConnection connection, QuicStream stream) {
                            try {
                                capturedOwner.set(connection);
                                captured.set(QuicServerService.initialRemoteAddress(connection));
                            } catch (Throwable failure) {
                                captureFailure.set(failure);
                            } finally {
                                accepted.countDown();
                            }
                        }
                    })
                    .handshakeTimeout(Duration.ofSeconds(3))
                    .idleTimeout(Duration.ofSeconds(15))
                    .start();

            QuicClientOptions options = QuicClientOptions.builder()
                    .alpn(QuicProtocol.ALPN_PACKET_V2)
                    .connectTimeout(Duration.ofSeconds(3))
                    .idleTimeout(Duration.ofSeconds(15))
                    .build();
            session = QuicClientTransport.connect("localhost", transport.port(), identity.pin(), options);

            // A payload sent by the client cannot alter the captured peer: the capture API only
            // reads the owning ServerConnection endpoint. Sending the first bytes also makes the
            // peer-initiated stream visible to Kwik (connect() alone creates the local stream lazily).
            OutputStream out = session.stream().getOutputStream();
            out.write("X-Forwarded-For: 198.51.100.77\r\nCLIENT_IP=198.51.100.78\r\n"
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            assertTrue(accepted.await(10, TimeUnit.SECONDS), "server must receive the packet-aware stream");
            assertNull(captureFailure.get());
            InetSocketAddress clientUdp = session.connection().getLocalAddress();
            assertNotNull(clientUdp);
            assertNotNull(clientUdp.getAddress());
            assertObservedPeerMatchesClient(clientUdp, captured.get());
            assertEquals(transport.localAddress().getPort(), transport.port(), "listener port sanity");
            assertNotEquals(transport.localAddress().getPort(), captured.get().getPort(),
                    "the captured peer must not be the server QUIC listener endpoint");
            assertTrue(capturedOwner.get() instanceof ServerConnection,
                    "the real Kwik server callback receives ServerConnection, not a client-supplied object");
        } finally {
            if (session != null) {
                session.close();
            }
            if (transport != null) {
                transport.close();
            }
            executor.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void realLoopbackMultiStreamCapturesOnePeerPerQuicConnectionAndSharesItAcrossAllFiveStreams() throws Exception {
        ExecutorService executor = newWorkerExecutor();
        Map<QuicConnection, LsfServerStreamGroup> groups = new ConcurrentHashMap<>();
        List<InetSocketAddress> observedPerStream = new CopyOnWriteArrayList<>();
        AtomicReference<Throwable> captureFailure = new AtomicReference<>();
        QuicServerTransport transport = null;
        QuicMultiStreamSession session = null;
        try {
            transport = QuicServerTransport.builder()
                    .port(0)
                    .bindAddress(LOOPBACK)
                    .alpn("p5d-peer-test-primary/1")
                    .keyMaterial(identity)
                    .executor(executor)
                    .streamHandler(stream -> { })
                    .additionalProtocol(QuicProtocol.ALPN_MULTI_STREAM_V2, new QuicServerTransport.ConnectionStreamHandler() {
                        @Override
                        public void accept(QuicConnection connection, QuicStream stream) {
                            try {
                                observedPerStream.add(QuicServerService.initialRemoteAddress(connection));
                            } catch (Throwable failure) {
                                captureFailure.compareAndSet(null, failure);
                            }
                            LsfServerStreamGroup group = groups.computeIfAbsent(connection,
                                    c -> new LsfServerStreamGroup(c, ProtocolLimits.PACKET_TRANSPORT));
                            group.acceptStream(stream);
                        }

                        @Override
                        public void onConnectionClosed(QuicConnection connection) {
                            Runnable cleanup = () -> {
                                LsfServerStreamGroup group = groups.remove(connection);
                                if (group != null) {
                                    group.close(0x50L, "peer-test QUIC connection closed");
                                }
                            };
                            try {
                                executor.execute(cleanup);
                            } catch (RuntimeException rejected) {
                                cleanup.run();
                            }
                        }
                    })
                    .maxBidirectionalStreams(8)
                    .maxTotalBidirectionalStreams(8)
                    .handshakeTimeout(Duration.ofSeconds(3))
                    .idleTimeout(Duration.ofSeconds(20))
                    .start();

            QuicClientOptions options = QuicClientOptions.builder()
                    .alpn(QuicProtocol.ALPN_MULTI_STREAM_V2)
                    .connectTimeout(Duration.ofSeconds(3))
                    .idleTimeout(Duration.ofSeconds(20))
                    .build();
            session = QuicClientTransport.connectMultiStream("localhost", transport.port(), identity.pin(),
                    options, ProtocolLimits.PACKET_TRANSPORT, Duration.ofSeconds(10));
            assertTrue(session.isOpen());
            assertTrue(session.manager().isReady());
            assertNull(captureFailure.get());
            InetSocketAddress clientUdp = session.connection().getLocalAddress();
            assertNotNull(clientUdp);
            assertEquals(5, observedPerStream.size(), "one accept per logical stream");
            for (InetSocketAddress peer : observedPerStream) {
                assertObservedPeerMatchesClient(clientUdp, peer);
            }
            assertEquals(observedPerStream.get(0), observedPerStream.get(1));
            assertEquals(observedPerStream.get(0), observedPerStream.get(4));
            assertEquals(1, groups.size(), "all five logical streams belong to one QUIC connection");
            LsfServerStreamGroup group = groups.values().iterator().next();
            assertEquals(5, group.streams().size());
        } finally {
            if (session != null) {
                session.close();
            }
            for (LsfServerStreamGroup group : groups.values()) {
                group.close();
            }
            groups.clear();
            if (transport != null) {
                transport.close();
            }
            executor.shutdownNow();
        }
    }

    /**
     * Kwik's QuicClientConnection#getLocalAddress() can report the wildcard address on a client
     * socket that was not bound explicitly, while the server observes the concrete loopback source
     * address of the datagram. Port equality plus a concrete loopback server observation is therefore
     * the correct end-to-end assertion; a non-wildcard client local address must match exactly.
     */
    private static void assertObservedPeerMatchesClient(InetSocketAddress clientLocal, InetSocketAddress observed) {
        assertNotNull(observed);
        assertNotNull(observed.getAddress());
        assertTrue(!observed.getAddress().isAnyLocalAddress(), "server must observe a concrete peer address");
        assertEquals(clientLocal.getPort(), observed.getPort(), "server-observed peer port must match client UDP source port");
        if (clientLocal.getAddress().isAnyLocalAddress()) {
            assertTrue(observed.getAddress().isLoopbackAddress(),
                    "for this IPv4 loopback server test, a wildcard client local address resolves to loopback");
        } else {
            assertEquals(clientLocal.getAddress(), observed.getAddress());
        }
    }

    private static ExecutorService newWorkerExecutor() {
        return Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "p5d-remote-peer-test-worker");
            thread.setDaemon(true);
            return thread;
        });
    }

    private static QuicConnection fakeConnection(InetSocketAddress remote) {
        return (QuicConnection) Proxy.newProxyInstance(
                QuicServerServiceRemotePeerTest.class.getClassLoader(),
                new Class<?>[]{QuicConnection.class, ServerConnection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getInitialRemoteAddress" -> remote;
                    case "getInitialClientAddress" -> remote == null ? null : remote.getAddress();
                    case "toString" -> "forged 198.51.100.77";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static QuicConnection proxy(Class<?> iface) {
        return (QuicConnection) Proxy.newProxyInstance(
                QuicServerServiceRemotePeerTest.class.getClassLoader(),
                new Class<?>[]{iface},
                (proxy, method, args) -> switch (method.getName()) {
                    case "toString" -> "plain QuicConnection without server endpoint";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) return false;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0.0f;
        if (type == double.class) return 0.0d;
        if (type == char.class) return (char) 0;
        return null;
    }
}

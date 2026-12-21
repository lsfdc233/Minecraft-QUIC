package top.lsfstudio.quic.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import top.lsfstudio.quic.connection.LsfConnectionContext;
import top.lsfstudio.quic.connection.LsfConnectionContextRegistry;
import top.lsfstudio.quic.connection.TransportMode;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsManager;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfServerStreamGroup;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Phase 5D follow-up (task-41): execute the REAL QuicServerService packet-aware handlers with
 * FakeConnection/FakeStream fixtures and assert the context that is actually registered for the
 * loopback handoff carries the fake ServerConnection's observed initial peer.
 *
 * <p>For /2, the production handlePacketAwareStream is invoked on a worker and a real loopback
 * ServerSocket is the backend. For /3, five StreamInit requests are passed to the production
 * handleMultiStream; its completion callback schedules the production startMultiSession on our
 * executor, which connects to the loopback backend. We only consume the one-shot registry context
 * in place of the not-yet-existing Minecraft Connection, then close the backend to let the real
 * handler finish and clean up.</p>
 */
class QuicServerServicePeerWiringTest {
    private static final Field STOPPING_FIELD = field("stopping");
    private static final Field STREAM_EXECUTOR_FIELD = field("streamExecutor");
    private static final Field STREAM_SLOTS_FIELD = field("streamSlots");
    private static final Field BACKEND_ADDRESS_FIELD = field("backendAddress");
    private static final Field BACKEND_PORT_FIELD = field("backendPort");
    private static final Field BACKEND_SOCKETS_FIELD = field("BACKEND_SOCKETS");
    private static final Field MULTI_GROUPS_FIELD = field("MULTI_GROUPS");
    private static final Field MULTI_GROUP_SLOTS_FIELD = field("MULTI_GROUP_SLOTS");
    private static final Field CLOSED_MULTI_CONNECTIONS_FIELD = field("CLOSED_MULTI_CONNECTIONS");

    private static final MethodHandle HANDLE_PACKET_AWARE_STREAM = staticHandle("handlePacketAwareStream",
            MethodType.methodType(void.class, QuicConnection.class, QuicStream.class));
    private static final MethodHandle HANDLE_MULTI_STREAM = staticHandle("handleMultiStream",
            MethodType.methodType(void.class, QuicConnection.class, QuicStream.class));

    private ExecutorService originalExecutor;
    private Semaphore originalSlots;
    private boolean originalStopping;
    private InetAddress originalBackendAddress;
    private int originalBackendPort;
    private Set<Socket> originalBackendSockets;
    private Map<QuicConnection, LsfServerStreamGroup> originalGroups;
    private Set<LsfServerStreamGroup> originalGroupSlots;
    private Set<QuicConnection> originalClosedConnections;
    private ExecutorService testExecutor;
    private Semaphore testSlots;

    @BeforeEach
    void installIsolatedServiceState() throws Exception {
        originalExecutor = (ExecutorService) STREAM_EXECUTOR_FIELD.get(null);
        originalSlots = (Semaphore) STREAM_SLOTS_FIELD.get(null);
        originalStopping = STOPPING_FIELD.getBoolean(null);
        originalBackendAddress = (InetAddress) BACKEND_ADDRESS_FIELD.get(null);
        originalBackendPort = BACKEND_PORT_FIELD.getInt(null);
        originalBackendSockets = new LinkedHashSet<>(backendSockets());
        originalGroups = new LinkedHashMap<>(multiGroups());
        originalGroupSlots = new LinkedHashSet<>(multiGroupSlots());
        originalClosedConnections = new LinkedHashSet<>(closedMultiConnections());

        multiGroups().clear();
        multiGroupSlots().clear();
        closedMultiConnections().clear();
        backendSockets().clear();
        LsfConnectionContextRegistry.clear();
        LsfDiagnosticsManager.resetForTests();

        STOPPING_FIELD.setBoolean(null, false);
        BACKEND_ADDRESS_FIELD.set(null, null);
        BACKEND_PORT_FIELD.setInt(null, -1);
        testSlots = new Semaphore(8, true);
        STREAM_SLOTS_FIELD.set(null, testSlots);
        testExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "p5d-peer-wiring-test-worker");
            thread.setDaemon(true);
            return thread;
        });
        STREAM_EXECUTOR_FIELD.set(null, testExecutor);
    }

    @AfterEach
    void restoreServiceState() throws Exception {
        try {
            LsfConnectionContextRegistry.clear();
            for (LsfServerStreamGroup group : List.copyOf(multiGroups().values())) {
                try {
                    group.close();
                } catch (RuntimeException ignored) {
                }
            }
            for (Socket socket : List.copyOf(backendSockets())) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
            if (testExecutor != null) {
                testExecutor.shutdownNow();
                testExecutor.awaitTermination(5, TimeUnit.SECONDS);
            }
        } finally {
            multiGroups().clear();
            multiGroupSlots().clear();
            closedMultiConnections().clear();
            backendSockets().clear();
            if (originalGroups != null) {
                multiGroups().putAll(originalGroups);
                multiGroupSlots().addAll(originalGroupSlots);
                closedMultiConnections().addAll(originalClosedConnections);
            }
            if (originalBackendSockets != null) {
                backendSockets().addAll(originalBackendSockets);
            }
            STOPPING_FIELD.setBoolean(null, originalStopping);
            STREAM_SLOTS_FIELD.set(null, originalSlots);
            STREAM_EXECUTOR_FIELD.set(null, originalExecutor);
            BACKEND_ADDRESS_FIELD.set(null, originalBackendAddress);
            BACKEND_PORT_FIELD.setInt(null, originalBackendPort);
            LsfDiagnosticsManager.resetForTests();
        }
    }

    @Test
    @Timeout(25)
    void productionPacketAwareHandlerRegistersItsContextWithTheFakeConnectionsPeer() throws Exception {
        InetSocketAddress peer = new InetSocketAddress(InetAddress.getByName("203.0.113.17"), 42424);
        MultiStreamTestSupport.FakeConnection connection = new MultiStreamTestSupport.FakeConnection();
        connection.remoteAddress = peer;
        MultiStreamTestSupport.FakeStream stream = new MultiStreamTestSupport.FakeStream(
                new byte[0], new ByteArrayOutputStream(), 0);

        try (ServerSocket backend = newBackend()) {
            useBackend(backend);
            AtomicReference<Throwable> workerFailure = new AtomicReference<>();
            AtomicReference<LsfConnectionContext> capturedContext = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try {
                    invokePacketAwareStream(connection.proxy, stream.proxy);
                } catch (Throwable failure) {
                    workerFailure.set(failure);
                }
            }, "p5d-peer-wiring-2c-handler");
            worker.setDaemon(true);
            worker.start();

            Socket accepted = null;
            try {
                accepted = backend.accept();
                InetSocketAddress sourceEndpoint = (InetSocketAddress) accepted.getRemoteSocketAddress();
                assertNotNull(sourceEndpoint);
                LsfConnectionContext context = LsfConnectionContextRegistry.takeServerBackend(sourceEndpoint);
                capturedContext.set(context);
                assertNotNull(context,
                        "production handlePacketAwareStream must register its context before connecting");
                assertEquals(TransportMode.QUIC_PACKET_V2, context.mode());
                assertTrue(context.isActive());
                assertEquals("127.0.0.1", context.targetHost());
                assertEquals(backend.getLocalPort(), context.targetPort());
                assertNotNull(context.remoteAddress(), "the registered /2 context must expose a remote peer");
                assertSame(peer, context.remoteAddress(),
                        "context.remoteAddress() must be the fake ServerConnection.getInitialRemoteAddress()");
                assertEquals(InetAddress.getByName("203.0.113.17"), context.remoteAddress().getAddress());
                assertEquals(42424, context.remoteAddress().getPort());
            } finally {
                if (accepted != null) {
                    accepted.close();
                }
                worker.join(5000);
                if (worker.isAlive()) {
                    worker.interrupt();
                    fail("handlePacketAwareStream did not finish after its backend socket was closed");
                }
            }

            assertNull(workerFailure.get(), () -> "production /2 handler failed: " + workerFailure.get());
            LsfConnectionContext context = capturedContext.get();
            assertNotNull(context);
            assertTrue(context.isClosed(), "the /2 handler finally must close the registered context");
            assertEquals(8, testSlots.availablePermits(), "the /2 handler must release its stream slot");
            assertTrue(backendSockets().isEmpty(), "the /2 handler must close/remove its backend socket");
        }
    }

    @Test
    @Timeout(30)
    void productionMultiStreamHandlersShareOneContextCarryingTheFakeConnectionsPeer() throws Exception {
        InetSocketAddress peer = new InetSocketAddress(InetAddress.getByName("203.0.113.29"), 45454);
        MultiStreamTestSupport.FakeConnection connection = new MultiStreamTestSupport.FakeConnection();
        connection.remoteAddress = peer;
        List<MultiStreamTestSupport.FakeStream> streams = new ArrayList<>();

        LsfConnectionContext captured;
        try (ServerSocket backend = newBackend()) {
            useBackend(backend);
            // Point the static backend at our listener before the fifth accept can complete the
            // group and schedule the production startMultiSession on testExecutor.
            for (StreamType type : StreamType.values()) {
                MultiStreamTestSupport.FakeStream stream = MultiStreamTestSupport.requestStream(
                        type, MultiStreamTestSupport.NONCE, new ByteArrayOutputStream());
                streams.add(stream);
                invokeHandleMultiStream(connection.proxy, stream.proxy);
            }
            // All five StreamInit requests have made the group READY. Its completion callback has
            // queued the production startMultiSession on testExecutor; connecting to our backend
            // proves that actual wiring executed (not just the initialRemoteAddress helper).
            Socket accepted = null;
            try {
                accepted = backend.accept();
                assertEquals(1, multiGroups().size(), "one QUIC connection must own exactly one group");
                LsfServerStreamGroup group = multiGroups().get(connection.proxy);
                assertNotNull(group, "production handleMultiStream must register the group for the fake connection");
                assertSame(connection.proxy, group.connection());
                assertTrue(group.isReady());
                assertEquals(5, group.streams().size(), "all five logical streams must belong to the same group");

                InetSocketAddress sourceEndpoint = (InetSocketAddress) accepted.getRemoteSocketAddress();
                assertNotNull(sourceEndpoint);
                captured = LsfConnectionContextRegistry.takeServerBackend(sourceEndpoint);
                assertNotNull(captured,
                        "production startMultiSession must register one context before connecting its backend");
                assertEquals(TransportMode.QUIC_MULTISTREAM_V2, captured.mode());
                assertTrue(captured.isActive());
                assertEquals("127.0.0.1", captured.targetHost());
                assertEquals(backend.getLocalPort(), captured.targetPort());
                assertSame(peer, captured.remoteAddress(),
                        "the /3 context must carry the fake ServerConnection.getInitialRemoteAddress()");
                assertEquals(5, captured.streamRouter().manager().contexts().size(),
                        "the single /3 context serves all five logical streams");
                assertEquals(1, multiGroups().size());
            } finally {
                if (accepted != null) {
                    accepted.close();
                }
            }
        }

        testExecutor.shutdown();
        assertTrue(testExecutor.awaitTermination(10, TimeUnit.SECONDS),
                "production startMultiSession must finish after its backend socket is closed");
        assertFalse(streams.isEmpty());
        assertTrue(captured.isClosed(), "the /3 handler finally must close the shared context");
        assertTrue(multiGroups().isEmpty(), "the /3 handler must clean up its group after the test");
        assertTrue(multiGroupSlots().isEmpty(), "the /3 handler must release the group-slot marker");
        assertEquals(8, testSlots.availablePermits(), "the /3 handler must release its stream slot");
        assertTrue(backendSockets().isEmpty(), "the /3 handler must close/remove its backend socket");
        assertEquals(0, LsfConnectionContextRegistry.pendingServerHandoffs());
    }

    private static ServerSocket newBackend() throws IOException {
        ServerSocket backend = new ServerSocket();
        backend.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 1);
        backend.setSoTimeout(5000);
        return backend;
    }

    private static void useBackend(ServerSocket backend) throws Exception {
        BACKEND_ADDRESS_FIELD.set(null, backend.getInetAddress());
        BACKEND_PORT_FIELD.setInt(null, backend.getLocalPort());
    }

    private static void invokePacketAwareStream(QuicConnection connection, QuicStream stream) {
        try {
            HANDLE_PACKET_AWARE_STREAM.invokeExact(connection, stream);
        } catch (Throwable throwable) {
            rethrow(throwable);
        }
    }

    private static void invokeHandleMultiStream(QuicConnection connection, QuicStream stream) {
        try {
            HANDLE_MULTI_STREAM.invokeExact(connection, stream);
        } catch (Throwable throwable) {
            rethrow(throwable);
        }
    }

    private static void rethrow(Throwable throwable) {
        if (throwable instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (throwable instanceof Error error) {
            throw error;
        }
        throw new AssertionError("unexpected checked exception from QuicServerService", throwable);
    }

    private static Field field(String name) {
        try {
            Field field = QuicServerService.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static MethodHandle staticHandle(String name, MethodType type) {
        try {
            return MethodHandles.privateLookupIn(QuicServerService.class, MethodHandles.lookup())
                    .findStatic(QuicServerService.class, name, type);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<QuicConnection, LsfServerStreamGroup> multiGroups() throws Exception {
        return (Map<QuicConnection, LsfServerStreamGroup>) MULTI_GROUPS_FIELD.get(null);
    }

    @SuppressWarnings("unchecked")
    private static Set<LsfServerStreamGroup> multiGroupSlots() throws Exception {
        return (Set<LsfServerStreamGroup>) MULTI_GROUP_SLOTS_FIELD.get(null);
    }

    @SuppressWarnings("unchecked")
    private static Set<QuicConnection> closedMultiConnections() throws Exception {
        return (Set<QuicConnection>) CLOSED_MULTI_CONNECTIONS_FIELD.get(null);
    }

    @SuppressWarnings("unchecked")
    private static Set<Socket> backendSockets() throws Exception {
        return (Set<Socket>) BACKEND_SOCKETS_FIELD.get(null);
    }
}

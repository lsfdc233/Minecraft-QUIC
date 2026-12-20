package top.lsfstudio.quic.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfServerStreamGroup;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 2D residual coverage: exercises the REAL QuicServerService registry/slot lifecycle
 * without starting a QUIC endpoint. Kwik's QuicConnection/QuicStream are interfaces, so
 * Proxy fakes plus reflection into the private static registry fields let the tests drive
 * the production handleMultiStream/handleMultiConnectionClosed paths deterministically.
 *
 * <p>Unit tests run without the Minecraft classpath, so private methods are reached through
 * MethodHandles (Class.getDeclaredMethod would force resolution of MinecraftServer).</p>
 */
class QuicServerServiceMultiStreamTest {
    private static final Field MULTI_GROUPS_FIELD = field("MULTI_GROUPS");
    private static final Field MULTI_GROUP_SLOTS_FIELD = field("MULTI_GROUP_SLOTS");
    private static final Field CLOSED_MULTI_CONNECTIONS_FIELD = field("CLOSED_MULTI_CONNECTIONS");
    private static final Field STREAM_SLOTS_FIELD = field("streamSlots");
    private static final Field STREAM_EXECUTOR_FIELD = field("streamExecutor");
    private static final Field STOPPING_FIELD = field("stopping");
    private static final Field BACKEND_SOCKETS_FIELD = field("BACKEND_SOCKETS");

    private static final MethodHandle HANDLE_MULTI_STREAM = staticHandle("handleMultiStream",
            MethodType.methodType(void.class, QuicConnection.class, QuicStream.class));
    private static final MethodHandle HANDLE_MULTI_CONNECTION_CLOSED = staticHandle("handleMultiConnectionClosed",
            MethodType.methodType(void.class, QuicConnection.class));

    private ExecutorService originalExecutor;
    private Semaphore originalSlots;
    private boolean originalStopping;
    private Map<QuicConnection, LsfServerStreamGroup> originalGroups;
    private Set<LsfServerStreamGroup> originalGroupSlots;
    private Set<QuicConnection> originalClosedConnections;
    private ExecutorService testExecutor;
    private Semaphore testSlots;
    private final AtomicInteger createdTestThreads = new AtomicInteger();

    @BeforeEach
    void installIsolatedServiceState() throws Exception {
        originalExecutor = (ExecutorService) STREAM_EXECUTOR_FIELD.get(null);
        originalSlots = (Semaphore) STREAM_SLOTS_FIELD.get(null);
        originalStopping = STOPPING_FIELD.getBoolean(null);
        originalGroups = new LinkedHashMap<>(multiGroups());
        originalGroupSlots = new LinkedHashSet<>(multiGroupSlots());
        originalClosedConnections = new LinkedHashSet<>(closedMultiConnections());
        multiGroups().clear();
        multiGroupSlots().clear();
        closedMultiConnections().clear();

        STOPPING_FIELD.setBoolean(null, false);
        testSlots = new Semaphore(1, true);
        STREAM_SLOTS_FIELD.set(null, testSlots);
        testExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "quic-service-test-worker");
            thread.setDaemon(true);
            createdTestThreads.incrementAndGet();
            return thread;
        });
        STREAM_EXECUTOR_FIELD.set(null, testExecutor);
    }

    @AfterEach
    void restoreServiceState() throws Exception {
        try {
            for (LsfServerStreamGroup group : List.copyOf(multiGroups().values())) {
                try {
                    group.close();
                } catch (RuntimeException ignored) {
                }
            }
            if (testExecutor != null) {
                testExecutor.shutdown();
                assertTrue(testExecutor.awaitTermination(5, TimeUnit.SECONDS),
                        "test stream executor did not finish pending cleanup");
            }
            multiGroups().clear();
            multiGroupSlots().clear();
            closedMultiConnections().clear();
            if (originalGroups != null) {
                multiGroups().putAll(originalGroups);
            }
            if (originalGroupSlots != null) {
                multiGroupSlots().addAll(originalGroupSlots);
            }
            if (originalClosedConnections != null) {
                closedMultiConnections().addAll(originalClosedConnections);
            }
            STOPPING_FIELD.setBoolean(null, originalStopping);
            STREAM_SLOTS_FIELD.set(null, originalSlots);
            STREAM_EXECUTOR_FIELD.set(null, originalExecutor);
        } finally {
            if (testExecutor != null) {
                testExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(15)
    void disconnectAfterGroupInsertClosesGroupReleasesPermitAndRejectsLateStreams() throws Exception {
        MultiStreamTestSupport.FakeConnection connection = new MultiStreamTestSupport.FakeConnection();
        ByteArrayOutputStream firstOutput = new ByteArrayOutputStream();
        MultiStreamTestSupport.FakeStream first = MultiStreamTestSupport.requestStream(
                StreamType.CONTROL, MultiStreamTestSupport.NONCE, firstOutput);

        invokeHandleMultiStream(connection.proxy, first.proxy);

        assertEquals(1, multiGroups().size());
        LsfServerStreamGroup group = multiGroups().get(connection.proxy);
        assertNotNull(group);
        assertSame(connection.proxy, group.connection());
        assertTrue(multiGroupSlots().contains(group));
        assertEquals(1, multiGroupSlots().size());
        assertFalse(group.isClosed());
        assertFalse(group.readyFuture().isDone(), "one of five streams must not complete readyFuture");
        assertEquals(0, testSlots.availablePermits(), "one permit must back the live group");
        MultiStreamTestSupport.assertAccept(firstOutput, StreamType.CONTROL);
        assertTrue(connection.closeCodes.isEmpty());

        invokeHandleMultiConnectionClosed(connection.proxy);
        awaitExecutorBarrier();

        assertTrue(group.isClosed());
        assertTrue(group.readyFuture().isCompletedExceptionally());
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> group.readyFuture().get(1, TimeUnit.SECONDS));
        assertInstanceOf(IOException.class, failure.getCause());
        assertTrue(multiGroups().isEmpty(), "MULTI_GROUPS must drop the disconnected pre-READY group");
        assertTrue(multiGroupSlots().isEmpty());
        assertEquals(1, testSlots.availablePermits(), "disconnect before READY must return the slot permit");
        assertEquals(List.of(0x50L), connection.closeCodes);
        assertEquals(List.of("QUIC connection closed"), connection.closeReasons);
        assertTrue(closedMultiConnections().contains(connection.proxy));
        assertTrue(backendSockets().isEmpty());

        // Duplicate disconnect callbacks and late streams must not leak or re-create a group.
        invokeHandleMultiConnectionClosed(connection.proxy);
        awaitExecutorBarrier();
        ByteArrayOutputStream lateOutput = new ByteArrayOutputStream();
        MultiStreamTestSupport.FakeStream late = MultiStreamTestSupport.requestStream(
                StreamType.REALTIME, MultiStreamTestSupport.NONCE, lateOutput);
        invokeHandleMultiStream(connection.proxy, late.proxy);
        awaitExecutorBarrier();

        assertEquals(1, testSlots.availablePermits());
        assertTrue(multiGroups().isEmpty());
        assertTrue(multiGroupSlots().isEmpty());
        assertEquals(1, connection.closeCodes.size(), "idempotent cleanup must close the connection only once");
        assertTrue(late.aborted(), "late stream for an already-closed connection must be aborted");
        assertEquals(0, late.inputOpens.get(), "late stream must be rejected before StreamInit parsing");
        assertEquals(0, lateOutput.size());
    }

    @Test
    @Timeout(15)
    void disconnectInsideComputeIfAbsentAfterClosedCheckStillCleansUpInsertedGroup() throws Exception {
        MultiStreamTestSupport.FakeConnection connection = new MultiStreamTestSupport.FakeConnection();
        AtomicInteger disconnectInvocations = new AtomicInteger();
        // The mapping function calls tryAcquire() after its CLOSED check and before the group is
        // inserted. Trigger the close listener exactly there to force the post-insert re-check.
        Semaphore racingSlots = new Semaphore(1, true) {
            @Override
            public boolean tryAcquire() {
                if (disconnectInvocations.compareAndSet(0, 1)) {
                    invokeHandleMultiConnectionClosed(connection.proxy);
                }
                return super.tryAcquire();
            }
        };
        STREAM_SLOTS_FIELD.set(null, racingSlots);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        MultiStreamTestSupport.FakeStream stream = MultiStreamTestSupport.requestStream(
                StreamType.CONTROL, MultiStreamTestSupport.NONCE, output);

        invokeHandleMultiStream(connection.proxy, stream.proxy);

        assertEquals(1, disconnectInvocations.get(), "disconnect must be injected inside the mapping");
        assertTrue(multiGroups().isEmpty(), "the inserted group must be removed by the post-insert check");
        assertTrue(multiGroupSlots().isEmpty());
        assertEquals(1, racingSlots.availablePermits(),
                "the permit acquired after the disconnect must be released exactly once");
        assertEquals(List.of(0x50L), connection.closeCodes);
        assertEquals(List.of("QUIC connection closed before group setup completed"), connection.closeReasons);
        assertTrue(closedMultiConnections().contains(connection.proxy));
        assertTrue(stream.aborted(), "the racing stream must be aborted");
        assertEquals(0, stream.inputOpens.get(), "the racing stream must never reach acceptStream");
        assertEquals(0, output.size());
        assertTrue(backendSockets().isEmpty());
    }

    @Test
    @Timeout(15)
    void disconnectBeforeGroupCreationInsideMappingSkipsPermitAndAborts() throws Exception {
        MultiStreamTestSupport.FakeConnection connection = new MultiStreamTestSupport.FakeConnection();
        AtomicInteger hookFiredAt = new AtomicInteger(-1);
        // Call #1 is the outer CLOSED check's WeakHashMap lookup; call #2 is the bucket hash
        // computed by ConcurrentHashMap.computeIfAbsent, i.e. after that outer check but before
        // the mapping's inner CLOSED check. Inject the listener there.
        connection.hashCodeHook = call -> {
            if (call == 2 && hookFiredAt.compareAndSet(-1, 2)) {
                invokeHandleMultiConnectionClosed(connection.proxy);
            }
        };
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        MultiStreamTestSupport.FakeStream stream = MultiStreamTestSupport.requestStream(
                StreamType.CONTROL, MultiStreamTestSupport.NONCE, output);

        invokeHandleMultiStream(connection.proxy, stream.proxy);

        assertEquals(2, hookFiredAt.get(),
                "expected the disconnect hook at the computeIfAbsent hash (second hashCode call)");
        assertTrue(multiGroups().isEmpty());
        assertTrue(multiGroupSlots().isEmpty());
        assertEquals(1, testSlots.availablePermits(),
                "no permit may be acquired when the mapping sees the closed marker");
        assertTrue(closedMultiConnections().contains(connection.proxy));
        assertTrue(stream.aborted());
        assertEquals(0, stream.inputOpens.get());
        assertEquals(0, output.size());
        assertTrue(connection.closeCodes.isEmpty(), "no group was created, so the connection is not closed by the service");
    }

    @Test
    @Timeout(15)
    void disconnectBeforeAnyGroupBlocksStreamWithoutAcquiringPermit() throws Exception {
        MultiStreamTestSupport.FakeConnection connection = new MultiStreamTestSupport.FakeConnection();
        invokeHandleMultiConnectionClosed(connection.proxy);
        awaitExecutorBarrier();

        assertTrue(multiGroups().isEmpty());
        assertTrue(multiGroupSlots().isEmpty());
        assertEquals(1, testSlots.availablePermits());

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        MultiStreamTestSupport.FakeStream stream = MultiStreamTestSupport.requestStream(
                StreamType.CONTROL, MultiStreamTestSupport.NONCE, output);
        invokeHandleMultiStream(connection.proxy, stream.proxy);

        assertTrue(stream.aborted());
        assertEquals(0, stream.inputOpens.get());
        assertEquals(0, output.size());
        assertTrue(multiGroups().isEmpty());
        assertTrue(multiGroupSlots().isEmpty());
        assertEquals(1, testSlots.availablePermits());
        assertTrue(connection.closeCodes.isEmpty());
    }

    @Test
    @Timeout(15)
    void permitLimitRejectsExtraConnectionAndRecoversAfterDisconnect() throws Exception {
        Semaphore limited = new Semaphore(1, true);
        STREAM_SLOTS_FIELD.set(null, limited);
        MultiStreamTestSupport.FakeConnection firstConnection = new MultiStreamTestSupport.FakeConnection();
        ByteArrayOutputStream firstOutput = new ByteArrayOutputStream();
        invokeHandleMultiStream(firstConnection.proxy, MultiStreamTestSupport.requestStream(
                StreamType.CONTROL, MultiStreamTestSupport.NONCE, firstOutput).proxy);
        assertEquals(0, limited.availablePermits());
        MultiStreamTestSupport.assertAccept(firstOutput, StreamType.CONTROL);

        MultiStreamTestSupport.FakeConnection secondConnection = new MultiStreamTestSupport.FakeConnection();
        ByteArrayOutputStream rejectedOutput = new ByteArrayOutputStream();
        MultiStreamTestSupport.FakeStream rejected = MultiStreamTestSupport.requestStream(
                StreamType.REALTIME, MultiStreamTestSupport.NONCE, rejectedOutput);
        invokeHandleMultiStream(secondConnection.proxy, rejected.proxy);

        assertEquals(1, multiGroups().size(), "only the connection holding the permit may have a group");
        assertTrue(multiGroups().containsKey(firstConnection.proxy));
        assertFalse(multiGroups().containsKey(secondConnection.proxy));
        assertEquals(1, multiGroupSlots().size());
        assertEquals(0, limited.availablePermits());
        assertTrue(rejected.aborted(), "permit exhaustion must abort the stream");
        assertEquals(0, rejected.inputOpens.get());
        assertEquals(0, rejectedOutput.size());
        assertTrue(secondConnection.closeCodes.isEmpty());

        // Disconnecting the holder must return the permit so the rejected connection can retry.
        invokeHandleMultiConnectionClosed(firstConnection.proxy);
        awaitExecutorBarrier();
        assertTrue(multiGroups().isEmpty());
        assertEquals(1, limited.availablePermits());

        ByteArrayOutputStream retryOutput = new ByteArrayOutputStream();
        invokeHandleMultiStream(secondConnection.proxy, MultiStreamTestSupport.requestStream(
                StreamType.CONTROL, MultiStreamTestSupport.NONCE, retryOutput).proxy);
        assertEquals(1, multiGroups().size());
        assertTrue(multiGroups().containsKey(secondConnection.proxy));
        assertEquals(0, limited.availablePermits());
        MultiStreamTestSupport.assertAccept(retryOutput, StreamType.CONTROL);

        invokeHandleMultiConnectionClosed(secondConnection.proxy);
        awaitExecutorBarrier();
        assertTrue(multiGroups().isEmpty());
        assertTrue(multiGroupSlots().isEmpty());
        assertEquals(1, limited.availablePermits());
        assertEquals(List.of(0x50L), secondConnection.closeCodes);
    }

    @Test
    @Timeout(30)
    void repeatedPreReadyDisconnectsWithEofFaultLeakNoGroupsPermitsThreadsOrSockets() throws Exception {
        StreamType[] types = StreamType.values();
        int cycles = 64;
        for (int cycle = 0; cycle < cycles; cycle++) {
            MultiStreamTestSupport.FakeConnection connection = new MultiStreamTestSupport.FakeConnection();
            StreamType type = types[cycle % types.length];
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            invokeHandleMultiStream(connection.proxy, MultiStreamTestSupport.requestStream(
                    type, MultiStreamTestSupport.NONCE, output).proxy);
            LsfServerStreamGroup group = multiGroups().get(connection.proxy);
            assertNotNull(group, "cycle " + cycle + " must create a group");
            assertEquals(0, testSlots.availablePermits(), "cycle " + cycle);
            MultiStreamTestSupport.assertAccept(output, type);

            // Fault injection: a second stream whose handshake hits clean EOF must only abort
            // itself; it must not consume another permit or damage the existing group.
            ByteArrayOutputStream eofOutput = new ByteArrayOutputStream();
            MultiStreamTestSupport.FakeStream eof = new MultiStreamTestSupport.FakeStream(new byte[0], eofOutput, 1000 + cycle);
            invokeHandleMultiStream(connection.proxy, eof.proxy);
            assertTrue(eof.aborted(), "clean EOF handshake must abort the stream (cycle " + cycle + ")");
            assertEquals(0, eofOutput.size(), "cycle " + cycle);
            assertEquals(1, multiGroups().size(), "cycle " + cycle);
            assertEquals(0, testSlots.availablePermits(), "cycle " + cycle);
            assertFalse(group.isClosed(), "cycle " + cycle);

            invokeHandleMultiConnectionClosed(connection.proxy);
            awaitExecutorBarrier();

            assertTrue(group.isClosed(), "cycle " + cycle);
            assertTrue(group.readyFuture().isCompletedExceptionally(), "cycle " + cycle);
            assertTrue(multiGroups().isEmpty(), "cycle " + cycle + ": MULTI_GROUPS leaked");
            assertTrue(multiGroupSlots().isEmpty(), "cycle " + cycle + ": MULTI_GROUP_SLOTS leaked");
            assertEquals(1, testSlots.availablePermits(), "cycle " + cycle + ": streamSlots permit leaked");
            assertEquals(List.of(0x50L), connection.closeCodes, "cycle " + cycle);
            assertTrue(backendSockets().isEmpty(), "cycle " + cycle + ": BACKEND_SOCKETS must stay empty pre-READY");
        }
        assertEquals(1, createdTestThreads.get(),
                "64 disconnect-cleanup cycles must reuse the one owned executor thread");
        assertEquals(1, testSlots.availablePermits());
        assertTrue(multiGroups().isEmpty());
        assertTrue(multiGroupSlots().isEmpty());
    }

    @Test
    @Timeout(30)
    void anyAcceptWriteOrFlushFailureClosesGroupFailsReadyAndReleasesPermit() throws Exception {
        StreamType[] types = StreamType.values();
        for (boolean failOnFlush : new boolean[]{false, true}) {
            for (int failIndex = 0; failIndex < types.length; failIndex++) {
                String scenario = "failOnFlush=" + failOnFlush + ", failIndex=" + failIndex;
                Semaphore slots = new Semaphore(1, true);
                STREAM_SLOTS_FIELD.set(null, slots);
                MultiStreamTestSupport.FakeConnection connection = new MultiStreamTestSupport.FakeConnection();
                MultiStreamTestSupport.FailingOutputStream failing =
                        new MultiStreamTestSupport.FailingOutputStream(failOnFlush);
                List<ByteArrayOutputStream> acceptedOutputs = new ArrayList<>();
                LsfServerStreamGroup group = null;
                for (int i = 0; i < failIndex; i++) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    invokeHandleMultiStream(connection.proxy,
                            MultiStreamTestSupport.requestStream(types[i], MultiStreamTestSupport.NONCE, out).proxy);
                    acceptedOutputs.add(out);
                    if (group == null) {
                        group = multiGroups().get(connection.proxy);
                        assertNotNull(group, scenario);
                    }
                    assertFalse(group.isClosed(), scenario);
                    assertFalse(group.readyFuture().isDone(), scenario);
                    assertEquals(0, slots.availablePermits(), scenario);
                    MultiStreamTestSupport.assertAccept(out, types[i]);
                }

                invokeHandleMultiStream(connection.proxy,
                        MultiStreamTestSupport.requestStream(types[failIndex], MultiStreamTestSupport.NONCE, failing).proxy);
                awaitExecutorBarrier();

                assertTrue(multiGroups().isEmpty(), scenario + ": MULTI_GROUPS must be empty");
                assertTrue(multiGroupSlots().isEmpty(), scenario + ": MULTI_GROUP_SLOTS must be empty");
                assertEquals(1, slots.availablePermits(), scenario + ": streamSlots permit must be released");
                assertEquals(List.of(LsfServerStreamGroup.PROTOCOL_ERROR), connection.closeCodes, scenario);
                assertEquals(List.of("failed to write StreamInit ACCEPT"), connection.closeReasons, scenario);
                assertEquals(1, failing.writeAttempts.get(), scenario);
                assertEquals(failOnFlush ? 1 : 0, failing.flushAttempts.get(), scenario);
                assertTrue(backendSockets().isEmpty(), scenario);
                final LsfServerStreamGroup failedGroup = group;
                if (failedGroup != null) {
                    assertTrue(failedGroup.isClosed(), scenario);
                    assertTrue(failedGroup.readyFuture().isCompletedExceptionally(), scenario);
                    ExecutionException readyError = assertThrows(ExecutionException.class,
                            () -> failedGroup.readyFuture().get(1, TimeUnit.SECONDS), scenario);
                    assertInstanceOf(IOException.class, readyError.getCause(), scenario);
                }
                for (int i = 0; i < acceptedOutputs.size(); i++) {
                    MultiStreamTestSupport.assertAccept(acceptedOutputs.get(i), types[i]);
                }
            }
        }
    }

    private void awaitExecutorBarrier() throws Exception {
        Future<?> barrier = testExecutor.submit(() -> { });
        barrier.get(5, TimeUnit.SECONDS);
    }

    private static void invokeHandleMultiStream(QuicConnection connection, QuicStream stream) {
        try {
            HANDLE_MULTI_STREAM.invokeExact(connection, stream);
        } catch (Throwable throwable) {
            rethrow(throwable);
        }
    }

    private static void invokeHandleMultiConnectionClosed(QuicConnection connection) {
        try {
            HANDLE_MULTI_CONNECTION_CLOSED.invokeExact(connection);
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

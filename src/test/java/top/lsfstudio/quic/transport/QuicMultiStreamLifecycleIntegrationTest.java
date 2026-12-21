package top.lsfstudio.quic.transport;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;
import top.lsfstudio.quic.stream.FrameStreams;
import top.lsfstudio.quic.stream.LsfServerStreamGroup;
import top.lsfstudio.quic.stream.LsfStreamContext;
import top.lsfstudio.quic.stream.LsfStreamManager;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 4D: real-UDP multi-stream (ALPN lsf-quic/3) lifecycle coverage beyond the happy path:
 * partial FIN (one stream half-closed while the other four remain usable), one-stream Stream
 * Reset, full five-stream FIN, server-initiated connection termination, and repeated
 * reset+close cycles with no group / permit / thread accumulation.
 *
 * <p>The server handler here is the same production building block used by QuicServerService:
 * one LsfServerStreamGroup per QuicConnection, with onConnectionClosed performing the removal
 * and group close. No Minecraft server, client or Login is involved.</p>
 */
class QuicMultiStreamLifecycleIntegrationTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;
    private static final InetAddress LOOPBACK_V4 = loopback();
    private static QuicTls.KeyMaterial identity;

    @BeforeAll
    static void generateIdentity() throws Exception {
        identity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(7));
    }

    // ------------------------------------------------------------------------------------
    // 4D.1 partial FIN
    // ------------------------------------------------------------------------------------

    @Test
    @Timeout(90)
    void partialFinOnOneStreamLeavesTheOtherStreamsUsableUntilAllFiveFinAndCloseCleansUp() throws Exception {
        try (P4dMultiStreamServer server = startServer(0, Duration.ofSeconds(15));
             ExecutorService io = newIoExecutor("p4d-multistream-io")) {
            QuicMultiStreamSession session = connect(server, Duration.ofSeconds(15));
            try {
                LsfServerStreamGroup group = awaitReadyGroup(server);
                assertEquals(1, server.groups.size());
                assertEquals(5, group.streams().size());
                assertEquals(5, group.manager().contexts().size());

                Frame bulkBefore = frame(StreamType.BULK, 2L, 0x11, "bulk-before-fin");
                session.writeFrame(bulkBefore);
                assertEquals(bulkBefore, readFrame(io, group.input(StreamType.BULK)),
                        "BULK data must flow before the partial FIN");
                Frame controlBefore = frame(StreamType.CONTROL, 2L, 0x12, "control-before-fin");
                session.writeFrame(controlBefore);
                assertEquals(controlBefore, readFrame(io, group.input(StreamType.CONTROL)));

                // Client half-closes ONLY BULK's sending direction (a single stream FIN).
                session.stream(StreamType.BULK).getOutputStream().close();
                assertNull(readFrame(io, group.input(StreamType.BULK)),
                        "only BULK must deliver a clean EOF after the partial FIN");
                assertTrue(session.isOpen(), "a single stream FIN must not close the QUIC connection");
                assertFalse(group.isClosed(), "the server group must survive a partial FIN at transport level");
                assertTrue(group.isReady(), "the other four logical contexts remain open");

                // The remaining four streams still carry data in both directions.
                Frame controlAfter = frame(StreamType.CONTROL, 3L, 0x13, "control-after-partial-fin");
                session.writeFrame(controlAfter);
                assertEquals(controlAfter, readFrame(io, group.input(StreamType.CONTROL)),
                        "CONTROL must still deliver after BULK was half-closed");
                Frame realtime = frame(StreamType.REALTIME, 2L, 0x14, "realtime-after-partial-fin");
                session.writeFrame(realtime);
                assertEquals(realtime, readFrame(io, group.input(StreamType.REALTIME)));
                Frame entity = frame(StreamType.ENTITY, 2L, 0x15, "server-to-client-entity");
                FrameStreams.writeFrameAndFlush(group.stream(StreamType.ENTITY).getOutputStream(), entity, LIMITS);
                assertEquals(entity, readRequired(io, session.input(StreamType.ENTITY)),
                        "server-to-client traffic on another stream must still work");
                // FIN is directional: the server may still write its half of the half-closed BULK stream.
                Frame bulkReply = frame(StreamType.BULK, 2L, 0x16, "server-half-on-half-closed-bulk");
                FrameStreams.writeFrameAndFlush(group.stream(StreamType.BULK).getOutputStream(), bulkReply, LIMITS);
                assertEquals(bulkReply, readRequired(io, session.input(StreamType.BULK)),
                        "the client's BULK input half must remain open after its output half was closed");

                // Now close the other four client output halves: EOF arrives on all five server readers.
                for (StreamType type : StreamType.values()) {
                    if (type != StreamType.BULK) {
                        session.stream(type).getOutputStream().close();
                    }
                }
                for (StreamType type : StreamType.values()) {
                    assertNull(readFrame(io, group.input(type)), "client FIN must be visible as EOF on " + type);
                }
                assertFalse(group.isClosed(), "five observed FINs alone do not silently close the server group");
                assertEquals(0, server.distinctCloseEvents(), "no connection close callback before the connection closes");

                // Server closes its five output halves; the client observes EOF on each logical stream.
                for (StreamType type : StreamType.values()) {
                    group.stream(type).getOutputStream().close();
                }
                for (StreamType type : StreamType.values()) {
                    assertNull(readFrame(io, session.input(type)), "server FIN must be visible as EOF on " + type);
                }

                // Closing the connection is the single lifecycle event that releases the server group.
                session.close();
                assertTrue(await(Duration.ofSeconds(10), () -> server.distinctCloseEvents() == 1),
                        "closing the QUIC connection must report exactly one closed connection via onConnectionClosed");
                assertTrue(await(Duration.ofSeconds(5), () -> server.groups.isEmpty()),
                        "the closed server group must be removed from the registry");
                assertFalse(session.isOpen());
                assertGroupFullyClosed(group);
                assertEquals(1, server.distinctCloseEvents(), "one distinct connection must be reported closed");
            } finally {
                session.close();
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // 4D.1 Stream Reset on a single stream
    // ------------------------------------------------------------------------------------

    @Test
    @Timeout(90)
    void singleStreamResetSurfacesAsIoExceptionOnThatStreamWhileOtherStreamsStayUsableThenCloseCleansUp() throws Exception {
        try (P4dMultiStreamServer server = startServer(0, Duration.ofSeconds(15));
             ExecutorService io = newIoExecutor("p4d-multistream-io")) {
            QuicMultiStreamSession session = connect(server, Duration.ofSeconds(15));
            try {
                LsfServerStreamGroup group = awaitReadyGroup(server);
                Frame bulk = frame(StreamType.BULK, 2L, 0x21, "bulk-before-reset");
                session.writeFrame(bulk);
                assertEquals(bulk, readFrame(io, group.input(StreamType.BULK)));

                session.stream(StreamType.BULK).resetStream(0x44L);
                IOException observed = awaitReadFailure(io, group.input(StreamType.BULK));
                System.out.println("[p4d-multistream] BULK reset surfaced as " + observed.getClass().getSimpleName()
                        + ": " + observed.getMessage());

                assertTrue(session.isOpen(), "resetting one stream must not by itself close the QUIC connection");
                assertFalse(group.isClosed(), "resetting one stream must not by itself close the server group");
                assertTrue(group.isReady(),
                        "at raw transport-group level the other four contexts remain OPEN/READY; " +
                                "the production relay is what fails the whole session");

                // Other streams are unaffected at the wire level.
                Frame realtime = frame(StreamType.REALTIME, 2L, 0x22, "realtime-after-bulk-reset");
                session.writeFrame(realtime);
                assertEquals(realtime, readFrame(io, group.input(StreamType.REALTIME)));
                Frame interaction = frame(StreamType.INTERACTION, 2L, 0x23, "interaction-after-bulk-reset");
                session.writeFrame(interaction);
                assertEquals(interaction, readFrame(io, group.input(StreamType.INTERACTION)));
                Frame entity = frame(StreamType.ENTITY, 2L, 0x24, "server-entity-after-reset");
                FrameStreams.writeFrameAndFlush(group.stream(StreamType.ENTITY).getOutputStream(), entity, LIMITS);
                assertEquals(entity, readRequired(io, session.input(StreamType.ENTITY)));

                // Using the reset stream afterwards fails locally and must never silently drop a frame.
                Frame afterReset = frame(StreamType.BULK, 3L, 0x25, "must-not-be-written");
                assertThrows(IOException.class, () -> session.writeFrame(afterReset),
                        "writing a Frame to a reset stream must fail loudly");

                session.close();
                assertTrue(await(Duration.ofSeconds(10), () -> server.distinctCloseEvents() == 1),
                        "closing the connection must report exactly one closed connection");
                assertTrue(await(Duration.ofSeconds(5), () -> server.groups.isEmpty()),
                        "the group must be removed after the connection close callback");
                assertGroupFullyClosed(group);
                assertFalse(session.isOpen());
            } finally {
                session.close();
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // 4D.1 QUIC closed (server side) while the client has not explicitly closed its objects
    // ------------------------------------------------------------------------------------

    @Test
    @Timeout(90)
    void serverInitiatedConnectionCloseIsObservedByClientStreamsAndStillReleasesServerGroup() throws Exception {
        P4dMultiStreamServer server = startServer(0, Duration.ofSeconds(15));
        ExecutorService io = newIoExecutor("p4d-multistream-io");
        QuicMultiStreamSession session = null;
        try {
            QuicMultiStreamSession connected = connect(server, Duration.ofSeconds(15));
            session = connected;
            LsfServerStreamGroup group = awaitReadyGroup(server);
            Frame probe = frame(StreamType.CONTROL, 2L, 0x31, "before-server-close");
            connected.writeFrame(probe);
            assertEquals(probe, readFrame(io, group.input(StreamType.CONTROL)));

            server.transport.close();
            assertTrue(await(Duration.ofSeconds(10), () -> !connected.isOpen()),
                    "a server-initiated QUIC close must make the client session report closed");
            awaitReadFailure(io, connected.input(StreamType.CONTROL));
            awaitReadFailure(io, connected.input(StreamType.BULK));
            assertThrows(IOException.class, () -> connected.writeFrame(frame(StreamType.REALTIME, 2L, 0x32, "after-close")),
                    "a frame written after the QUIC connection closed must be rejected");
            assertTrue(await(Duration.ofSeconds(10), () -> server.distinctCloseEvents() == 1),
                    "server-side connection close callback must report the closed connection");
            assertTrue(await(Duration.ofSeconds(5), () -> server.groups.isEmpty()));
            assertGroupFullyClosed(group);

            // The client application-level manager is closed by the explicit session close path;
            // QUIC connection loss alone only flips isOpen(), the production relay reacts by calling close().
            session.close();
            assertEquals(LsfStreamManager.State.CLOSED, session.manager().state());
            for (LsfStreamContext context : session.manager().contexts()) {
                assertFalse(context.isOpen());
                assertEquals(LsfStreamContext.State.CLOSED, context.state());
            }
            assertEquals(1, server.distinctCloseEvents(), "closing the already-dead session must not report another closed connection");
        } finally {
            if (session != null) {
                session.close();
            }
            server.close();
            io.shutdownNow();
        }
    }

    // ------------------------------------------------------------------------------------
    // 4D.3 repeated resets/close cycles must not accumulate sessions/groups/threads
    // ------------------------------------------------------------------------------------

    @Test
    @Timeout(150)
    void repeatedStreamResetThenCloseCyclesLeaveNoGroupsPermitsOrWorkerThreadAccumulation() throws Exception {
        Set<Long> baselineThreads = livePlatformThreadIds();
        int cycles = 8;
        try (P4dMultiStreamServer server = startServer(0, Duration.ofSeconds(15));
             ExecutorService io = newIoExecutor("p4d-multistream-io")) {
            for (int cycle = 0; cycle < cycles; cycle++) {
                QuicMultiStreamSession session = connect(server, Duration.ofSeconds(15));
                try {
                    LsfServerStreamGroup group = awaitReadyGroup(server);
                    assertEquals(1, server.groups.size(), "cycle " + cycle + " must have exactly one live group");
                    StreamType victim = StreamType.values()[cycle % StreamType.values().length];
                    session.stream(victim).resetStream(0x40L + cycle);
                    IOException reset = awaitReadFailure(io, group.input(victim));
                    assertNotNull(reset, "cycle " + cycle + " victim " + victim);
                    assertTrue(group.isReady(), "cycle " + cycle + " other streams must stay usable after a single reset");
                    StreamType healthy = victim == StreamType.CONTROL ? StreamType.REALTIME : StreamType.CONTROL;
                    Frame probe = frame(healthy, 2L, 0x40 + cycle, "cycle-" + cycle + "-" + healthy);
                    session.writeFrame(probe);
                    assertEquals(probe, readFrame(io, group.input(healthy)),
                            "cycle " + cycle + " must still carry frames on a healthy stream");
                } finally {
                    session.close();
                }
                int expectedCloses = cycle + 1;
                assertTrue(await(Duration.ofSeconds(10), () -> server.distinctCloseEvents() == expectedCloses),
                        "cycle " + cycle + ": expected " + expectedCloses + " closed connections, got " + server.distinctCloseEvents());
                assertTrue(await(Duration.ofSeconds(5), () -> server.groups.isEmpty()),
                        "cycle " + cycle + ": server group registry must be empty again");
            }
            assertEquals(cycles, server.distinctCloseEvents());
            assertTrue(server.groups.isEmpty());
            assertTrue(server.createdWorkerThreads.get() <= 3,
                    "one cached executor thread should serve all sequential cycles, created=" + server.createdWorkerThreads.get());
        }
        assertTrue(await(Duration.ofSeconds(15), () -> newKwikThreads(baselineThreads).isEmpty()),
                "after the cycles, no Kwik or harness threads may remain: " + newKwikThreads(baselineThreads));
        assertTrue(workerThreads().isEmpty(), "no server worker threads may remain: " + workerThreads());
    }

    // ------------------------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------------------------

    private static InetAddress loopback() {
        try {
            return InetAddress.getByName("127.0.0.1");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static ExecutorService newIoExecutor(String name) {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name(name + "-", 0).factory());
    }

    private static boolean await(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(25);
        }
        return condition.getAsBoolean();
    }

    private static P4dMultiStreamServer startServer(int port, Duration idleTimeout) throws Exception {
        return new P4dMultiStreamServer(identity, port, idleTimeout);
    }

    private static QuicMultiStreamSession connect(P4dMultiStreamServer server, Duration idleTimeout) throws Exception {
        QuicClientOptions options = QuicClientOptions.builder()
                .alpn(QuicProtocol.ALPN_MULTI_STREAM_V2)
                .connectTimeout(Duration.ofSeconds(3))
                .idleTimeout(idleTimeout)
                .build();
        return QuicClientTransport.connectMultiStream("127.0.0.1", server.transport.port(), identity.pin(),
                options, LIMITS, Duration.ofSeconds(10));
    }

    private static LsfServerStreamGroup awaitReadyGroup(P4dMultiStreamServer server) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            for (LsfServerStreamGroup candidate : new ArrayList<>(server.groups.values())) {
                if (candidate.awaitReady(Duration.ofMillis(50))) {
                    return candidate;
                }
            }
            Thread.sleep(25);
        }
        throw new AssertionError("server group did not become READY; groups=" + server.groups.size()
                + " closeEvents=" + server.closeEvents.get());
    }

    private static void assertGroupFullyClosed(LsfServerStreamGroup group) {
        assertTrue(group.isClosed(), "server group must be closed");
        assertEquals(LsfStreamManager.State.CLOSED, group.manager().state(), "manager state must be CLOSED");
        for (LsfStreamContext context : group.manager().contexts()) {
            assertEquals(LsfStreamContext.State.CLOSED, context.state(),
                    "context " + context.streamType() + " must be CLOSED after cleanup");
            assertFalse(context.isOpen());
        }
    }

    private static Frame frame(StreamType type, long sequence, int packetMarker, String payload) {
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        byte[] data = new byte[bytes.length + 1];
        data[0] = (byte) packetMarker;
        System.arraycopy(bytes, 0, data, 1, bytes.length);
        return new Frame(FrameType.MINECRAFT_PACKET, 0, type, type.defaultPriority(), sequence, 0L, 0, data);
    }

    private static Frame readFrame(ExecutorService io, FrameInputStream reader) throws Exception {
        Future<Frame> future = io.submit(reader::readFrame);
        try {
            return future.get(8, TimeUnit.SECONDS);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw failure;
        } finally {
            future.cancel(true);
        }
    }

    private static Frame readRequired(ExecutorService io, FrameInputStream reader) throws Exception {
        Frame frame = readFrame(io, reader);
        assertNotNull(frame, "expected a frame, got clean EOF");
        return frame;
    }

    private static IOException awaitReadFailure(ExecutorService io, FrameInputStream reader) throws Exception {
        Future<Frame> future = io.submit(reader::readFrame);
        try {
            Frame unexpected = future.get(8, TimeUnit.SECONDS);
            throw new AssertionError("expected an IOException from the stream reader, got: " + unexpected);
        } catch (ExecutionException failure) {
            assertInstanceOf(IOException.class, failure.getCause(),
                    "a reset/aborted stream must surface as IOException, got " + failure.getCause());
            return (IOException) failure.getCause();
        } finally {
            future.cancel(true);
        }
    }

    private static Set<Long> livePlatformThreadIds() {
        Set<Long> ids = new HashSet<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            ids.add(thread.threadId());
        }
        return ids;
    }

    private static List<String> workerThreads() {
        List<String> names = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith(P4dMultiStreamServer.WORKER_PREFIX)) {
                names.add(thread.getName());
            }
        }
        return names;
    }

    private static List<String> newKwikThreads(Set<Long> baselineIds) {
        List<String> names = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (!thread.isAlive() || baselineIds.contains(thread.threadId())) {
                continue;
            }
            String name = thread.getName();
            if (name.startsWith("receiver") || name.startsWith("sender") || name.startsWith("idle-timer")
                    || name.startsWith("callbacks-") || name.startsWith("datagram-frame-handler")
                    || name.startsWith("scheduler") || name.startsWith("loss-detection")
                    || name.startsWith("server receive loop") || name.startsWith("server connector shared executor")
                    || name.startsWith("p4d-")) {
                names.add(name + "#" + thread.threadId());
            }
        }
        return names;
    }
}
package top.lsfstudio.quic.bridge;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import top.lsfstudio.quic.backpressure.LsfSpillPolicy;
import top.lsfstudio.quic.connection.LsfConnectionContext;
import top.lsfstudio.quic.connection.TransportMode;
import top.lsfstudio.quic.diagnostics.LsfConnectionMetrics;
import top.lsfstudio.quic.diagnostics.LsfConnectionSnapshot;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsManager;
import top.lsfstudio.quic.diagnostics.LsfRole;
import top.lsfstudio.quic.diagnostics.LsfTransportMetrics;
import top.lsfstudio.quic.ordering.LsfFrameRef;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 5A acceptance: the real MultiStreamRelay fed through loopback sockets and piped remote
 * streams reports accurate per-connection counters, gauges and spill values that match the actual
 * spill files, without cross-connection contamination, and clears when the context closes.
 */
class LsfRelayDiagnosticsTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;
    private static final ProtocolLimits SMALL_LIMITS = new ProtocolLimits(1024, 1000, 4096, 24_000L, 2_400L, 250L);

    @BeforeEach
    void resetBefore() {
        LsfDiagnosticsManager.resetForTests();
    }

    @AfterEach
    void resetAfter() {
        LsfDiagnosticsManager.resetForTests();
    }

    private static final class Fixture implements AutoCloseable {
        final ServerSocket serverSocket;
        final Socket localPeer;
        final Socket localRelay;
        final EnumMap<StreamType, FrameInputStream> readers = new EnumMap<>(StreamType.class);
        final EnumMap<StreamType, OutputStream> relayOutputs = new EnumMap<>(StreamType.class);
        final EnumMap<StreamType, PipedOutputStream> remoteWriters = new EnumMap<>(StreamType.class);
        final EnumMap<StreamType, PipedInputStream> peerInputs = new EnumMap<>(StreamType.class);
        final AtomicBoolean remoteAborted = new AtomicBoolean(false);

        Fixture(ProtocolLimits limits) throws IOException {
            serverSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            localPeer = new Socket("127.0.0.1", serverSocket.getLocalPort());
            localPeer.setSoTimeout(5_000);
            localRelay = serverSocket.accept();
            for (StreamType type : StreamType.values()) {
                PipedInputStream readerIn = new PipedInputStream(64 * 1024);
                PipedOutputStream remoteWriter = new PipedOutputStream(readerIn);
                remoteWriters.put(type, remoteWriter);
                readers.put(type, new FrameInputStream(readerIn, limits));
                PipedInputStream peerIn = new PipedInputStream(64 * 1024);
                PipedOutputStream relayOut = new PipedOutputStream(peerIn);
                peerInputs.put(type, peerIn);
                relayOutputs.put(type, relayOut);
            }
        }

        Runnable abortAction() {
            return () -> {
                remoteAborted.set(true);
                for (PipedOutputStream writer : remoteWriters.values()) {
                    try {
                        writer.close();
                    } catch (IOException ignored) {
                    }
                }
            };
        }

        void closeLocalInputAndRemoteWriters() {
            try {
                localPeer.shutdownOutput();
            } catch (IOException ignored) {
            }
            for (PipedOutputStream writer : remoteWriters.values()) {
                try {
                    writer.close();
                } catch (IOException ignored) {
                }
            }
        }

        @Override
        public void close() {
            for (PipedOutputStream writer : remoteWriters.values()) {
                try { writer.close(); } catch (IOException ignored) { }
            }
            for (OutputStream writer : relayOutputs.values()) {
                try { writer.close(); } catch (IOException ignored) { }
            }
            for (PipedInputStream in : peerInputs.values()) {
                try { in.close(); } catch (IOException ignored) { }
            }
            try { localPeer.close(); } catch (IOException ignored) { }
            try { localRelay.close(); } catch (IOException ignored) { }
            try { serverSocket.close(); } catch (IOException ignored) { }
        }
    }

    private static ExecutorService newPool() {
        return Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "relay-diagnostics-test");
            thread.setDaemon(true);
            return thread;
        });
    }

    private static LsfConnectionContext clientContext(String host) {
        return LsfConnectionContext.negotiating(TransportMode.QUIC_PACKET_V2, host, 25565,
                LIMITS, null);
    }

    private static Frame packet(StreamType type, long sequence, long dependency, byte[] payload) {
        return new Frame(FrameType.MINECRAFT_PACKET, 0, type, type.defaultPriority(), sequence,
                dependency, 0, payload);
    }

    private static LsfConnectionSnapshot find(LsfTransportMetrics snapshot, long id) {
        return snapshot.connections().stream().filter(c -> c.id() == id).findFirst().orElse(null);
    }

    private static void awaitUntil(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10L);
        }
        assertTrue(condition.getAsBoolean(), "timed out waiting for " + what);
    }

    @Test
    @Timeout(40)
    void twoRelaysReportPerConnectionTrafficGaugesAndTotalsWithoutCrossTalk() throws Exception {
        LsfConnectionContext ctxA = clientContext("a.example.test");
        LsfConnectionContext ctxB = clientContext("b.example.test");
        LsfConnectionMetrics metricsA = LsfDiagnosticsManager.attachContext(ctxA, LsfRole.CLIENT);
        LsfConnectionMetrics metricsB = LsfDiagnosticsManager.attachContext(ctxB, LsfRole.CLIENT);
        ctxA.markActive();
        ctxB.markActive();
        ExecutorService pool = newPool();
        try (Fixture a = new Fixture(LIMITS); Fixture b = new Fixture(LIMITS)) {
            Future<Boolean> resultA = pool.submit(() -> MultiStreamRelay.pump(a.localRelay, a.readers,
                    a.relayOutputs, LIMITS, a.abortAction(), "diag-relay-a", LsfSpillPolicy.disabled(), metricsA));
            Future<Boolean> resultB = pool.submit(() -> MultiStreamRelay.pump(b.localRelay, b.readers,
                    b.relayOutputs, LIMITS, b.abortAction(), "diag-relay-b", LsfSpillPolicy.disabled(), metricsB));

            Frame aOutbound = packet(StreamType.REALTIME, 2L, 0L, new byte[]{1, 2, 3});
            byte[] aOutboundWire = FrameCodec.encode(aOutbound, LIMITS);
            byte[] bOutbound1 = FrameCodec.encode(packet(StreamType.INTERACTION, 2L, 0L, new byte[]{4, 5}), LIMITS);
            byte[] bOutbound2 = FrameCodec.encode(packet(StreamType.INTERACTION, 3L, 0L, new byte[]{6, 7, 8, 9}), LIMITS);
            a.localPeer.getOutputStream().write(aOutboundWire);
            a.localPeer.getOutputStream().flush();
            b.localPeer.getOutputStream().write(bOutbound1);
            b.localPeer.getOutputStream().write(bOutbound2);
            b.localPeer.getOutputStream().flush();

            FrameInputStream aPeerRealtime = new FrameInputStream(a.peerInputs.get(StreamType.REALTIME), LIMITS);
            assertNotNull(aPeerRealtime.readFrame(), "relay A must forward its REALTIME frame");
            FrameInputStream bPeerInteraction = new FrameInputStream(b.peerInputs.get(StreamType.INTERACTION), LIMITS);
            assertNotNull(bPeerInteraction.readFrame());
            assertNotNull(bPeerInteraction.readFrame());

            byte[] aInboundWire = FrameCodec.encode(packet(StreamType.REALTIME, 2L, 0L, new byte[]{9, 9, 9}), LIMITS);
            a.remoteWriters.get(StreamType.REALTIME).write(aInboundWire);
            a.remoteWriters.get(StreamType.REALTIME).flush();
            FrameInputStream aLocalInbound = new FrameInputStream(a.localPeer.getInputStream(), LIMITS);
            Frame received = aLocalInbound.readFrame();
            assertNotNull(received);
            assertEquals(StreamType.REALTIME, received.streamType());
            assertArrayEquals(new byte[]{9, 9, 9}, received.payload());

            awaitUntil("per-connection relay counters", () -> {
                LsfTransportMetrics snapshot = LsfDiagnosticsManager.snapshot();
                LsfConnectionSnapshot connA = find(snapshot, ctxA.id());
                LsfConnectionSnapshot connB = find(snapshot, ctxB.id());
                return connA != null && connB != null
                        && connA.relay().outboundFrames() == 1L
                        && connA.relay().inboundFrames() == 1L
                        && connA.relay().scheduledFrames() == 1L
                        && connB.relay().outboundFrames() == 2L
                        && connB.relay().inboundFrames() == 0L
                        && connB.relay().scheduledFrames() == 2L;
            });

            LsfTransportMetrics snapshot = LsfDiagnosticsManager.snapshot();
            LsfConnectionSnapshot connA = find(snapshot, ctxA.id());
            LsfConnectionSnapshot connB = find(snapshot, ctxB.id());
            assertNotNull(connA);
            assertNotNull(connB);
            assertEquals(aOutboundWire.length, connA.relay().outboundBytes());
            assertEquals(aInboundWire.length, connA.relay().inboundBytes());
            assertEquals(1L, connA.relay().stream(StreamType.REALTIME).outboundFrames());
            assertEquals(1L, connA.relay().stream(StreamType.REALTIME).inboundFrames());
            assertEquals(0L, connA.relay().stream(StreamType.INTERACTION).outboundFrames());
            assertEquals(0L, connA.relay().stream(StreamType.INTERACTION).inboundBytes());
            assertEquals(2L, connB.relay().stream(StreamType.INTERACTION).outboundFrames());
            assertEquals(bOutbound1.length + bOutbound2.length, connB.relay().outboundBytes());
            assertEquals(0L, connB.relay().stream(StreamType.REALTIME).outboundFrames());
            assertEquals(0L, connB.relay().stream(StreamType.REALTIME).inboundFrames());
            assertEquals(3L, snapshot.totalFramesSent());
            assertEquals(aOutboundWire.length + bOutbound1.length + bOutbound2.length, snapshot.totalBytesSent());
            assertEquals(1L, snapshot.totalFramesReceived());
            assertEquals(aInboundWire.length, snapshot.totalBytesReceived());
            assertEquals(3L, snapshot.totalScheduledFrames());
            assertEquals(0L, snapshot.totalQueuedBytes());
            assertEquals(0L, snapshot.totalQueuedFrames());
            assertEquals(0L, snapshot.totalMailboxBytes());
            assertEquals(0L, snapshot.totalSpillPendingBytes());
            assertEquals(0L, snapshot.totalDependencyPending());
            assertEquals(2, snapshot.activeConnections());
            assertFalse(connA.relay().spillEnabled());
            assertTrue(connA.quic().available() == false, "no Kwik stats source was attached in this relay-only test");
            // The relay metrics stay attached as the final view until the context closes.
            assertFalse(a.remoteAborted.get());
            assertFalse(b.remoteAborted.get());

            a.closeLocalInputAndRemoteWriters();
            b.closeLocalInputAndRemoteWriters();
            assertFalse(resultA.get(8, TimeUnit.SECONDS), "relay A should end cleanly");
            assertFalse(resultB.get(8, TimeUnit.SECONDS), "relay B should end cleanly");
            assertFalse(a.remoteAborted.get());
            assertFalse(b.remoteAborted.get());

            LsfTransportMetrics afterRelay = LsfDiagnosticsManager.snapshot();
            assertEquals(2, afterRelay.activeConnections());
            assertEquals(3L, afterRelay.totalFramesSent(), "counters remain readable until the connection context closes");

            ctxA.close();
            assertEquals(1, LsfDiagnosticsManager.snapshot().activeConnections());
            assertEquals(ctxB.id(), LsfDiagnosticsManager.snapshot().connections().get(0).id());
            assertEquals(1L, LsfDiagnosticsManager.snapshot().totalConnectionsClosed());
            ctxB.close();
            LsfTransportMetrics closed = LsfDiagnosticsManager.snapshot();
            assertEquals(0, closed.activeConnections());
            assertEquals(2L, closed.totalConnectionsClosed());
        } finally {
            pool.shutdownNow();
            ctxA.close();
            ctxB.close();
        }
    }

    @Test
    @Timeout(40)
    void dependencyPendingGaugeShowsCrossStreamWaitAndThenClears() throws Exception {
        LsfConnectionContext ctx = clientContext("dependency.example.test");
        LsfConnectionMetrics metrics = LsfDiagnosticsManager.attachContext(ctx, LsfRole.CLIENT);
        ctx.markActive();
        ExecutorService pool = newPool();
        try (Fixture fixture = new Fixture(LIMITS)) {
            Future<Boolean> result = pool.submit(() -> MultiStreamRelay.pump(fixture.localRelay, fixture.readers,
                    fixture.relayOutputs, LIMITS, fixture.abortAction(), "diag-relay-dependency",
                    LsfSpillPolicy.disabled(), metrics));
            long dependency = LsfFrameRef.encodeDependency(StreamType.REALTIME, 2L);
            Frame waiting = packet(StreamType.BULK, 2L, dependency, new byte[]{4, 4});
            Frame target = packet(StreamType.REALTIME, 2L, 0L, new byte[]{1, 1});
            fixture.remoteWriters.get(StreamType.BULK).write(FrameCodec.encode(waiting, LIMITS));
            fixture.remoteWriters.get(StreamType.BULK).flush();

            awaitUntil("dependency pending gauge", () -> {
                LsfConnectionSnapshot conn = find(LsfDiagnosticsManager.snapshot(), ctx.id());
                return conn != null
                        && conn.relay().dependencyPending() == 1L
                        && conn.relay().stream(StreamType.BULK).dependencyPending() == 1L
                        && "WAITING_DEPENDENCY".equals(conn.relay().stream(StreamType.BULK).state())
                        && conn.relay().inboundFrames() == 0L;
            });
            LsfConnectionSnapshot waitingSnapshot = find(LsfDiagnosticsManager.snapshot(), ctx.id());
            assertEquals(1L, waitingSnapshot.relay().dependencyFramesWithDependency());
            assertEquals(1L, waitingSnapshot.relay().stream(StreamType.BULK).dependencyPending());
            assertEquals(0L, waitingSnapshot.relay().stream(StreamType.REALTIME).dependencyPending());
            assertEquals(1L, LsfDiagnosticsManager.snapshot().totalDependencyPending());

            fixture.remoteWriters.get(StreamType.REALTIME).write(FrameCodec.encode(target, LIMITS));
            fixture.remoteWriters.get(StreamType.REALTIME).flush();
            FrameInputStream localInbound = new FrameInputStream(fixture.localPeer.getInputStream(), LIMITS);
            Frame first = localInbound.readFrame();
            Frame second = localInbound.readFrame();
            assertNotNull(first);
            assertNotNull(second);
            assertEquals(StreamType.REALTIME, first.streamType(), "the dependency target is delivered first");
            assertEquals(StreamType.BULK, second.streamType());
            assertArrayEquals(new byte[]{4, 4}, second.payload());

            awaitUntil("dependency release", () -> {
                LsfConnectionSnapshot conn = find(LsfDiagnosticsManager.snapshot(), ctx.id());
                return conn != null && conn.relay().dependencyPending() == 0L
                        && conn.relay().inboundFrames() == 2L
                        && conn.relay().stream(StreamType.REALTIME).inboundFrames() == 1L
                        && conn.relay().stream(StreamType.BULK).inboundFrames() == 1L;
            });
            LsfConnectionSnapshot released = find(LsfDiagnosticsManager.snapshot(), ctx.id());
            assertEquals(0L, released.relay().dependencyPending());
            assertEquals(1L, released.relay().dependencyFramesWithDependency());
            assertEquals(FrameCodec.encode(waiting, LIMITS).length + FrameCodec.encode(target, LIMITS).length,
                    released.relay().inboundBytes());
            assertEquals(2L, LsfDiagnosticsManager.snapshot().totalFramesReceived());
            assertEquals(0L, LsfDiagnosticsManager.snapshot().totalDependencyPending());

            fixture.closeLocalInputAndRemoteWriters();
            assertFalse(result.get(8, TimeUnit.SECONDS));
            ctx.close();
            assertEquals(0, LsfDiagnosticsManager.snapshot().activeConnections());
        } finally {
            pool.shutdownNow();
            ctx.close();
        }
    }

    @Test
    @Timeout(50)
    void queueBackpressureAndSpillGaugesMatchTheActualSpillFiles(@TempDir Path spillDir) throws Exception {
        LsfConnectionContext ctx = clientContext("spill.example.test");
        LsfConnectionMetrics metrics = LsfDiagnosticsManager.attachContext(ctx, LsfRole.CLIENT);
        ctx.markActive();
        ExecutorService pool = newPool();
        CountDownLatch bulkWriteEntered = new CountDownLatch(1);
        CountDownLatch releaseBulk = new CountDownLatch(1);
        LsfSpillPolicy spillPolicy = LsfSpillPolicy.enabled(spillDir, 64L * 1024L, 128L * 1024L);
        try (Fixture fixture = new Fixture(SMALL_LIMITS)) {
            OutputStream originalBulk = fixture.relayOutputs.get(StreamType.BULK);
            fixture.relayOutputs.put(StreamType.BULK, new OutputStream() {
                private final AtomicBoolean firstWrite = new AtomicBoolean(true);

                @Override
                public void write(int b) throws IOException {
                    write(new byte[]{(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (firstWrite.compareAndSet(true, false)) {
                        bulkWriteEntered.countDown();
                        try {
                            releaseBulk.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("interrupted while simulating blocked BULK writer", e);
                        }
                    }
                    originalBulk.write(bytes, offset, length);
                }

                @Override
                public void flush() throws IOException {
                    originalBulk.flush();
                }

                @Override
                public void close() throws IOException {
                    originalBulk.close();
                }
            });

            Future<Boolean> result = pool.submit(() -> MultiStreamRelay.pump(fixture.localRelay, fixture.readers,
                    fixture.relayOutputs, SMALL_LIMITS, fixture.abortAction(), "diag-relay-spill",
                    spillPolicy, metrics));

            byte[][] payloads = new byte[10][600];
            long encodedTotal = 0L;
            for (int i = 0; i < payloads.length; i++) {
                java.util.Arrays.fill(payloads[i], (byte) (i + 1));
                byte[] wire = FrameCodec.encode(packet(StreamType.BULK, 2L + i, 0L, payloads[i]), SMALL_LIMITS);
                encodedTotal += wire.length;
                fixture.localPeer.getOutputStream().write(wire);
            }
            fixture.localPeer.getOutputStream().flush();
            final long expectedEncodedTotal = encodedTotal;
            assertTrue(bulkWriteEntered.await(5, TimeUnit.SECONDS), "BULK writer must block on its first write");

            awaitUntil("spill/queue/backpressure gauges", () -> {
                LsfConnectionSnapshot conn = find(LsfDiagnosticsManager.snapshot(), ctx.id());
                if (conn == null) {
                    return false;
                }
                long pending = conn.relay().spillPendingFrames();
                long queued = conn.relay().queuedFrames();
                long mailbox = conn.relay().mailboxFrames();
                return conn.relay().outboundFrames() == 0L
                        && pending >= 1L
                        && conn.relay().spillPendingBytes() > 0L
                        && conn.relay().spillFileBytes() > 0L
                        && queued >= 1L
                        && mailbox >= 1L
                        && pending + queued + mailbox == payloads.length
                        && conn.relay().stream(StreamType.BULK).flowBlocked()
                        && conn.relay().queuedBytes() > 0L
                        && conn.relay().queueOldestAgeNanos() > 0L;
            });

            // Wait for a quiescent spill state while the BULK writer stays blocked: the refill loop may
            // still be moving records from the spill file into the memory queue, and compaction may
            // reclaim an already-consumed prefix. Measure real files between two identical snapshots.
            LsfConnectionSnapshot blocked = null;
            long diskBytes = 0L;
            for (int attempt = 0; attempt < 100 && blocked == null; attempt++) {
                LsfConnectionSnapshot before = find(LsfDiagnosticsManager.snapshot(), ctx.id());
                if (before == null || before.relay().spillPendingFrames() < 1L) {
                    Thread.sleep(10L);
                    continue;
                }
                List<Path> sessionDirectories;
                try (Stream<Path> listing = Files.list(spillDir)) {
                    sessionDirectories = listing.toList();
                }
                assertEquals(1, sessionDirectories.size(), "one relay owns exactly one spill session directory");
                long measured = 0L;
                try (Stream<Path> files = Files.list(sessionDirectories.get(0))) {
                    for (Path file : files.toList()) {
                        measured += Files.size(file);
                    }
                }
                LsfConnectionSnapshot after = find(LsfDiagnosticsManager.snapshot(), ctx.id());
                if (after != null
                        && after.relay().spillPendingFrames() == before.relay().spillPendingFrames()
                        && after.relay().spillDeliveredFrames() == before.relay().spillDeliveredFrames()
                        && after.relay().spillFileBytes() == before.relay().spillFileBytes()
                        && after.relay().spillFileBytes() == measured) {
                    blocked = after;
                    diskBytes = measured;
                } else {
                    Thread.sleep(10L);
                }
            }
            assertNotNull(blocked, "spill state should settle while the BULK writer stays blocked");
            assertTrue(diskBytes > 0L);
            assertTrue(blocked.relay().spillEnabled());
            assertEquals("FLOW_BLOCKED", blocked.relay().stream(StreamType.BULK).state());
            assertEquals(blocked.relay().spillPendingBytes(), blocked.relay().stream(StreamType.BULK).spillPendingBytes());
            assertEquals(blocked.relay().spillPendingFrames(), blocked.relay().stream(StreamType.BULK).spillPendingFrames());
            assertTrue(blocked.relay().spillFileBytes() >= blocked.relay().spillPendingBytes(),
                    "the spill file must at least contain the pending tail");
            assertTrue(blocked.relay().spillFileBytes()
                            <= blocked.relay().spillPendingBytes() + blocked.relay().spillDeliveredBytes(),
                    "consumed records are either still a prefix of the file or were reclaimed by compaction");
            long reclaimedBytes = blocked.relay().spillPendingBytes() + blocked.relay().spillDeliveredBytes()
                    - blocked.relay().spillFileBytes();
            assertTrue(reclaimedBytes >= 0L);
            if (reclaimedBytes > 0L) {
                assertTrue(blocked.relay().spillCompactions() > 0L || blocked.relay().spillTruncations() > 0L,
                        "a file smaller than pending + delivered requires compaction or drain truncation");
            }
            assertEquals(blocked.relay().spillAppendedBytes(),
                    blocked.relay().spillDeliveredBytes() + blocked.relay().spillPendingBytes());
            assertTrue(blocked.relay().scheduledFrames() >= 1L);
            assertEquals(blocked.relay().scheduledFrames(), blocked.relay().stream(StreamType.BULK).scheduledFrames());
            assertEquals(0L, blocked.relay().stream(StreamType.REALTIME).outboundFrames());
            assertEquals(blocked.relay().spillFileBytes(), diskBytes,
                    "snapshot spill bytes must equal the real spill file size");
            assertTrue(blocked.relay().spillAppendedBytes() >= diskBytes);
            LsfTransportMetrics current = LsfDiagnosticsManager.snapshot();
            LsfConnectionSnapshot currentConnection = find(current, ctx.id());
            assertNotNull(currentConnection);
            assertEquals(currentConnection.relay().spillFileBytes(), current.totalSpillFileBytes());
            assertEquals(currentConnection.relay().queuedBytes(), current.totalQueuedBytes());

            releaseBulk.countDown();
            awaitUntil("spill drain and FIN bookkeeping", () -> {
                LsfConnectionSnapshot conn = find(LsfDiagnosticsManager.snapshot(), ctx.id());
                return conn != null && conn.relay().outboundFrames() == payloads.length
                        && conn.relay().outboundBytes() == expectedEncodedTotal
                        && conn.relay().spillPendingFrames() == 0L
                        && conn.relay().spillPendingBytes() == 0L
                        && conn.relay().queuedFrames() == 0L
                        && conn.relay().mailboxFrames() == 0L
                        && !conn.relay().stream(StreamType.BULK).flowBlocked()
                        && conn.relay().spillDeliveredFrames() == conn.relay().spillAppendedFrames();
            });
            FrameInputStream bulkPeer = new FrameInputStream(fixture.peerInputs.get(StreamType.BULK), SMALL_LIMITS);
            for (int i = 0; i < payloads.length; i++) {
                Frame received = bulkPeer.readFrame();
                assertNotNull(received);
                assertEquals(StreamType.BULK, received.streamType());
                assertEquals(2L + i, received.sequence(), "spill FIFO order must be preserved");
                assertArrayEquals(payloads[i], received.payload());
            }
            LsfConnectionSnapshot drained = find(LsfDiagnosticsManager.snapshot(), ctx.id());
            assertEquals(10L, drained.relay().outboundFrames());
            assertEquals(expectedEncodedTotal, drained.relay().outboundBytes());
            assertEquals(10L, drained.relay().stream(StreamType.BULK).outboundFrames());
            assertEquals(10L, drained.relay().stream(StreamType.BULK).scheduledFrames());
            assertEquals(0L, drained.relay().spillPendingFrames());
            assertEquals(0L, drained.relay().spillPendingBytes());
            assertEquals(0L, drained.relay().spillFileBytes());
            assertEquals(drained.relay().spillAppendedFrames(), drained.relay().spillDeliveredFrames());
            assertEquals(drained.relay().spillAppendedBytes(), drained.relay().spillDeliveredBytes());
            assertTrue(drained.relay().spillAppendedFrames() >= 1L);
            assertTrue(drained.relay().stream(StreamType.BULK).schedulerDeficitBytes() <= 0L ||
                    drained.relay().stream(StreamType.BULK).scheduledFrames() == 10L);
            assertEquals("IDLE", drained.relay().stream(StreamType.BULK).state());

            fixture.closeLocalInputAndRemoteWriters();
            assertFalse(result.get(8, TimeUnit.SECONDS));
            ctx.close();
            assertEquals(0, LsfDiagnosticsManager.snapshot().activeConnections());
        } finally {
            releaseBulk.countDown();
            pool.shutdownNow();
            ctx.close();
        }
    }
}
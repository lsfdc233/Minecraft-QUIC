package top.lsfstudio.quic.bridge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import top.lsfstudio.quic.ordering.LsfDependencyTracker;
import top.lsfstudio.quic.ordering.LsfFrameRef;
import top.lsfstudio.quic.ordering.LsfPacketOrderingManager;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamInit;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;
import top.lsfstudio.quic.stream.LsfStreamManager;
import top.lsfstudio.quic.stream.LsfStreamRouter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 3C acceptance: real sender {@link LsfStreamRouter} hot-chain dependency labels are carried
 * over Frame v2 wire bytes into the real relay receiver ordering manager and deliver in allocation
 * order despite reordered per-stream arrival. Also pins the deterministic receiver-timeout vs
 * sender-writer-stall budget mismatch (5 s vs 30 s) using a logical clock. S3/S4 remain outside
 * the hot chain as an explicitly documented boundary, not as a completed dependency extension.
 */
class Phase3DependencyRelayAcceptanceTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;
    private static final byte[] NONCE = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};

    private static LsfStreamRouter readyRouter() {
        LsfStreamManager manager = new LsfStreamManager(LsfStreamManager.Role.CLIENT, NONCE, LIMITS);
        for (StreamType type : StreamType.values()) {
            manager.beginClientStream(type);
            manager.acceptServerResponse(type, StreamInit.accept(type, NONCE).toFrame(1L));
        }
        return new LsfStreamRouter(manager);
    }

    private static byte[] payload(int marker) {
        return new byte[]{(byte) marker, (byte) (marker * 7), (byte) (marker * 13)};
    }

    private static Frame localFrame(StreamType type, long sequence, long dependency, int marker) {
        return new Frame(FrameType.MINECRAFT_PACKET, 0, type, type.defaultPriority(), sequence, dependency, 0, payload(marker));
    }

    @Test
    @Timeout(30)
    void hotChainFromRouterDeliversInAllocationOrderAcrossReorderedStreamsWhileS3S4StayIndependent() throws Exception {
        LsfStreamRouter router = readyRouter();
        // Allocation order = sender API call order. Interleave all five streams; S3/S4 have no dependency.
        List<Frame> allocation = new ArrayList<>();
        allocation.add(router.newOutboundPacketFrame(StreamType.CONTROL, 0x00, payload(1)));      // C2 (first hot)
        allocation.add(router.newOutboundPacketFrame(StreamType.ENTITY, 0x58, payload(2)));       // E2 (S3)
        allocation.add(router.newOutboundPacketFrame(StreamType.REALTIME, 0x1A, payload(3)));     // R2 -> C2
        allocation.add(router.newOutboundPacketFrame(StreamType.INTERACTION, 0x36, payload(4)));  // I2 -> R2
        allocation.add(router.newOutboundPacketFrame(StreamType.BULK, 0x27, payload(5)));         // B2 (S4)
        allocation.add(router.newOutboundPacketFrame(StreamType.CONTROL, 0x00, payload(6)));      // C3 -> I2
        allocation.add(router.newOutboundPacketFrame(StreamType.CONTROL, 0x00, payload(7)));      // C4 same stream, no dep
        allocation.add(router.newOutboundPacketFrame(StreamType.REALTIME, 0x1A, payload(8)));     // R3 -> C4
        allocation.add(router.newOutboundPacketFrame(StreamType.ENTITY, 0x58, payload(9)));       // E3 (S3)
        allocation.add(router.newOutboundPacketFrame(StreamType.INTERACTION, 0x36, payload(10))); // I3 -> R3
        allocation.add(router.newOutboundPacketFrame(StreamType.REALTIME, 0x1A, payload(11)));    // R4 -> I3
        allocation.add(router.newOutboundPacketFrame(StreamType.CONTROL, 0x00, payload(12)));     // C5 -> R4
        assertEquals(12, allocation.size());
        Map<String, Frame> byKey = new java.util.LinkedHashMap<>();
        for (Frame frame : allocation) {
            byKey.put(frame.streamType() + "#" + frame.sequence(), frame);
        }
        // Sanity: the production router really labeled the hot chain (cross-stream only), S3/S4 stay free.
        assertEquals(Frame.DEPENDENCY_NONE, byKey.get("CONTROL#2").dependency());
        assertEquals(LsfFrameRef.encodeDependency(StreamType.CONTROL, 2), byKey.get("REALTIME#2").dependency());
        assertEquals(LsfFrameRef.encodeDependency(StreamType.REALTIME, 2), byKey.get("INTERACTION#2").dependency());
        assertEquals(LsfFrameRef.encodeDependency(StreamType.INTERACTION, 2), byKey.get("CONTROL#3").dependency());
        assertEquals(Frame.DEPENDENCY_NONE, byKey.get("CONTROL#4").dependency(), "same-stream successor uses FIFO, not a field");
        assertEquals(LsfFrameRef.encodeDependency(StreamType.CONTROL, 4), byKey.get("REALTIME#3").dependency());
        assertEquals(LsfFrameRef.encodeDependency(StreamType.REALTIME, 3), byKey.get("INTERACTION#3").dependency());
        assertEquals(LsfFrameRef.encodeDependency(StreamType.INTERACTION, 3), byKey.get("REALTIME#4").dependency());
        assertEquals(LsfFrameRef.encodeDependency(StreamType.REALTIME, 4), byKey.get("CONTROL#5").dependency());
        for (String free : List.of("ENTITY#2", "ENTITY#3", "BULK#2")) {
            assertEquals(Frame.DEPENDENCY_NONE, byKey.get(free).dependency(), "S3/S4 are outside the hot chain: " + free);
        }

        try (Phase3RelayHarness h = new Phase3RelayHarness()) {
            h.releaseAllOutputs();
            h.localPeer.setSoTimeout(15000);
            ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "phase3-dependency-relay-pump");
                thread.setDaemon(true);
                return thread;
            });
            try {
                Future<Boolean> result = executor.submit(() -> MultiStreamRelay.pump(
                        h.localRelay, h.readers, h.pumpOutputs, LIMITS, h.abortAction(), "phase3-dependency-relay"));
                FrameInputStream localIn = new FrameInputStream(h.localPeer.getInputStream(), LIMITS);
                // Arrival order deliberately differs from allocation order: S2 frames first (they
                // depend on S1/S0), then S3 (must not be blocked), then S1, S4, then S0 last.
                h.remoteWriters.get(StreamType.INTERACTION).write(h.encode(byKey.get("INTERACTION#2")));
                h.remoteWriters.get(StreamType.INTERACTION).write(h.encode(byKey.get("INTERACTION#3")));
                h.remoteWriters.get(StreamType.INTERACTION).flush();
                h.remoteWriters.get(StreamType.ENTITY).write(h.encode(byKey.get("ENTITY#2")));
                h.remoteWriters.get(StreamType.ENTITY).flush();
                Frame firstDelivered = localIn.readFrame();
                assertEquals(byKey.get("ENTITY#2"), firstDelivered,
                        "S3 must be delivered immediately even while earlier-allocated hot frames wait");

                h.remoteWriters.get(StreamType.REALTIME).write(h.encode(byKey.get("REALTIME#2")));
                h.remoteWriters.get(StreamType.REALTIME).write(h.encode(byKey.get("REALTIME#3")));
                h.remoteWriters.get(StreamType.REALTIME).write(h.encode(byKey.get("REALTIME#4")));
                h.remoteWriters.get(StreamType.REALTIME).flush();
                h.remoteWriters.get(StreamType.BULK).write(h.encode(byKey.get("BULK#2")));
                h.remoteWriters.get(StreamType.BULK).flush();
                Frame secondDelivered = localIn.readFrame();
                assertEquals(byKey.get("BULK#2"), secondDelivered,
                        "S4 is dependency-free and also not blocked behind pending hot frames (documented gap: no S3/S4 causal ordering)");

                // Now release the causal chain by letting S0 arrive; all remaining hot frames release
                // in sender allocation order even though S2/S1 arrived far earlier.
                for (String key : List.of("CONTROL#2", "CONTROL#3", "CONTROL#4", "CONTROL#5")) {
                    h.remoteWriters.get(StreamType.CONTROL).write(h.encode(byKey.get(key)));
                }
                h.remoteWriters.get(StreamType.CONTROL).flush();
                h.remoteWriters.get(StreamType.ENTITY).write(h.encode(byKey.get("ENTITY#3")));
                h.remoteWriters.get(StreamType.ENTITY).flush();

                List<Frame> delivered = new ArrayList<>();
                delivered.add(firstDelivered);
                delivered.add(secondDelivered);
                for (int i = 0; i < 10; i++) {
                    Frame frame = localIn.readFrame();
                    assertTrue(frame != null, "expected all 12 frames to be delivered, got " + (delivered.size() + i));
                    delivered.add(frame);
                }
                assertEquals(12, delivered.size());
                // Full set is delivered exactly once, with dependency fields intact.
                for (Frame expected : allocation) {
                    assertTrue(delivered.contains(expected), "missing/modified delivered frame " + expected);
                }
                // Hot (S0/S1/S2) subsequence must exactly equal the sender allocation order.
                List<Frame> hotAllocation = allocation.stream().filter(f -> isHot(f.streamType())).toList();
                List<Frame> hotDelivered = delivered.stream().filter(f -> isHot(f.streamType())).toList();
                assertEquals(9, hotAllocation.size());
                assertEquals(hotAllocation, hotDelivered,
                        "S0/S1/S2 causal chain must preserve allocation order under arbitrary per-stream arrival");
                // S3/S4 delivered positions are not part of that order (observed: first two).
                assertTrue(isHot(hotAllocation.get(0).streamType()));
                assertEquals(StreamType.CONTROL, hotDelivered.get(0).streamType());
                assertEquals(2L, hotDelivered.get(0).sequence());
                assertEquals(StreamType.CONTROL, hotDelivered.get(8).streamType());
                assertEquals(5L, hotDelivered.get(8).sequence());

                h.localPeer.shutdownOutput();
                h.closeRemoteWriters();
                assertFalse(result.get(10, TimeUnit.SECONDS), "clean teardown after causal release");
                assertFalse(h.remoteAborted.get(), "no ordering timeout or failure expected in this causal run");
            } finally {
                executor.shutdownNow();
            }
        }
    }

    private static boolean isHot(StreamType type) {
        return type == StreamType.CONTROL || type == StreamType.REALTIME || type == StreamType.INTERACTION;
    }

    private static Frame minimalFrame(StreamType type, long sequence, long dependency, int marker) {
        return localFrame(type, sequence, dependency, marker);
    }

    @Test
    void dependencyTimeoutOutlastsWriterStallBudgetAndFailsAfterIt() {
        long dependencyTimeout = MultiStreamRelay.relayDependencyTimeoutNanos(
                MultiStreamRelay.DEFAULT_WRITER_STALL_TIMEOUT);
        long writerStallBudget = MultiStreamRelay.DEFAULT_WRITER_STALL_TIMEOUT.toNanos();
        assertEquals(Duration.ofSeconds(35).toNanos(), dependencyTimeout);
        assertTrue(dependencyTimeout > writerStallBudget,
                "receiver dependency timeout must outlast the sender writer-stall budget");
        // The helper also stays consistent for custom (shorter) writer budgets and keeps its 5 s floor.
        assertEquals(Duration.ofSeconds(7).toNanos(),
                MultiStreamRelay.relayDependencyTimeoutNanos(Duration.ofSeconds(2)));
        assertEquals(Duration.ofMillis(5_100).toNanos(),
                MultiStreamRelay.relayDependencyTimeoutNanos(Duration.ofMillis(100)));

        LsfDependencyTracker tracker = new LsfDependencyTracker(dependencyTimeout,
                LIMITS.maxPendingFrames(), LIMITS.maxPendingFrames());
        LsfPacketOrderingManager<Frame> manager = new LsfPacketOrderingManager<>(LIMITS, tracker);
        for (StreamType type : StreamType.values()) {
            manager.primeInboundStream(type, 2L);
        }
        Frame control2 = minimalFrame(StreamType.CONTROL, 2L, Frame.DEPENDENCY_NONE, 21);
        Frame realtime2 = minimalFrame(StreamType.REALTIME, 2L,
                LsfFrameRef.encodeDependency(StreamType.CONTROL, 2L), 22);
        Frame interaction2 = minimalFrame(StreamType.INTERACTION, 2L,
                LsfFrameRef.encodeDependency(StreamType.REALTIME, 2L), 23);
        long t0 = 1_000L;
        // Reordered arrival of the hot chain: S2 then S1 wait for the still-in-flight S0 target.
        assertTrue(manager.submit(new LsfFrameRef(StreamType.INTERACTION, 2L), interaction2.dependency(),
                interaction2, t0).isEmpty());
        assertTrue(manager.submit(new LsfFrameRef(StreamType.REALTIME, 2L), realtime2.dependency(),
                realtime2, t0).isEmpty());
        assertEquals(2, manager.pendingFrames());

        // At the old 5 s point, and even at the 30 s writer budget, the receiver must still wait.
        manager.checkTimeouts(t0 + Duration.ofSeconds(5).toNanos());
        assertEquals(2, manager.pendingFrames());
        manager.checkTimeouts(t0 + writerStallBudget - 1L);
        assertEquals(2, manager.pendingFrames());
        manager.checkTimeouts(t0 + dependencyTimeout - 1L);
        assertEquals(2, manager.pendingFrames());
        assertThrows(LsfPacketOrderingManager.OrderingException.class,
                () -> manager.checkTimeouts(t0 + dependencyTimeout),
                "exactly the post-stall dependency timeout: fail closed");

        // After timeout the session must be reset before reuse; a fresh target on the new
        // connection satisfies fresh waits normally and releases the dependent in order.
        manager.reset();
        for (StreamType type : StreamType.values()) {
            manager.primeInboundStream(type, 2L);
        }
        assertEquals(List.of(), manager.submit(new LsfFrameRef(StreamType.INTERACTION, 2L),
                interaction2.dependency(), interaction2, 2L));
        Frame freshRealtime2 = minimalFrame(StreamType.REALTIME, 2L, Frame.DEPENDENCY_NONE, 24);
        var delivered = manager.submit(new LsfFrameRef(StreamType.REALTIME, 2L), 0L, freshRealtime2, 3L);
        assertEquals(List.of(StreamType.REALTIME, StreamType.INTERACTION),
                delivered.stream().map(d -> d.frame().streamType()).toList(),
                "fresh S1 target releases itself and the queued S2 dependent in stream order");
        assertEquals(0, manager.pendingFrames());
    }
}

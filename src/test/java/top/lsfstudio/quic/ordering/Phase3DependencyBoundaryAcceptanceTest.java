package top.lsfstudio.quic.ordering;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 3C boundary acceptance: reconnect/reset must not reuse an old epoch's delivered watermark
 * or pending waits, and the default ProtocolLimits dependency timeout fires exactly at its bound
 * and fails closed (relay runs its own 5 s tracker, covered separately).
 */
class Phase3DependencyBoundaryAcceptanceTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;

    private static LsfFrameRef ref(StreamType type, long sequence) {
        return new LsfFrameRef(type, sequence);
    }

    private static List<LsfFrameRef> frames(List<LsfPacketOrderingManager.Delivered<String>> delivered) {
        return delivered.stream().map(LsfPacketOrderingManager.Delivered::frame).toList();
    }

    private static void primeAll(LsfPacketOrderingManager<String> manager) {
        for (StreamType type : StreamType.values()) {
            manager.primeInboundStream(type, 2L);
        }
    }

    @Test
    void resetIsolatesReconnectEpochsOldWatermarksAndOldPendingWaiters() {
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(LIMITS);
        primeAll(manager);
        // Connection/epoch 1: S1#2 was delivered, so old-epoch I2 can be released immediately.
        var first = manager.submit(ref(StreamType.REALTIME, 2), 0L, "r2-old", 0L);
        assertEquals(List.of(ref(StreamType.REALTIME, 2)), frames(first));
        var dependent = manager.submit(ref(StreamType.INTERACTION, 2),
                LsfFrameRef.encodeDependency(StreamType.REALTIME, 2), "i2-old", 0L);
        assertEquals(List.of(ref(StreamType.INTERACTION, 2)), frames(dependent));
        // A second old-epoch waiter stays pending (its target never arrives).
        assertTrue(manager.submit(ref(StreamType.INTERACTION, 3),
                LsfFrameRef.encodeDependency(StreamType.REALTIME, 3), "i3-old-wait", 0L).isEmpty());
        assertEquals(1, manager.pendingFrames());
        assertEquals(2L, manager.deliveredCount(StreamType.REALTIME));

        manager.reset(); // reconnect / new epoch
        assertEquals(0, manager.pendingFrames(), "old-epoch pending waiters must be dropped");
        assertEquals(0, manager.dependencyTracker().pendingCount());
        assertEquals(0, manager.dependencyTracker().deliveredHistorySize());
        for (StreamType type : StreamType.values()) {
            assertEquals(0L, manager.deliveredCount(type));
            assertEquals(1L, manager.expectedInbound(type));
        }
        manager.checkTimeouts(Long.MAX_VALUE / 4); // no stale waiter may time out/fail the new epoch

        // Connection/epoch 2: prime again; the same numeric target R#2 is NOT delivered yet.
        primeAll(manager);
        long oldTargetDependency = LsfFrameRef.encodeDependency(StreamType.REALTIME, 2);
        var newWaiter = manager.submit(ref(StreamType.INTERACTION, 2), oldTargetDependency,
                "i2-new-waits-for-new-r2", 1L);
        assertTrue(newWaiter.isEmpty(),
                "old epoch delivered watermark must not satisfy a new-epoch dependency on R#2");
        assertEquals(1, manager.pendingFrames());
        manager.checkTimeouts(1L + manager.dependencyTracker().timeoutNanos() - 1L);
        var released = manager.submit(ref(StreamType.REALTIME, 2), 0L, "r2-new", 2L);
        assertEquals(List.of("r2-new", "i2-new-waits-for-new-r2"),
                released.stream().map(LsfPacketOrderingManager.Delivered::payload).toList(),
                "new-epoch target releases its dependent in causal order");
        assertEquals(0, manager.pendingFrames());
        // The old-epoch waiter I3 must not reappear in the new connection.
        assertTrue(manager.submit(ref(StreamType.BULK, 2), 0L, "b2-new", 3L).size() == 1);
        assertEquals(0, manager.pendingFrames());
    }

    @Test
    void defaultDependencyTimeoutBoundaryIsExactAt250MsAndFailsClosedThenResetRecovers() {
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(LIMITS);
        long timeoutNanos = manager.dependencyTracker().timeoutNanos();
        assertEquals(250_000_000L, timeoutNanos, "ProtocolLimits.PACKET_TRANSPORT default wait is 250 ms");
        primeAll(manager);
        long t0 = 5_000_000_000L;
        assertTrue(manager.submit(ref(StreamType.INTERACTION, 2),
                LsfFrameRef.encodeDependency(StreamType.REALTIME, 2), "i2-wait", t0).isEmpty());
        assertEquals(1, manager.pendingFrames());
        manager.checkTimeouts(t0 + timeoutNanos - 1L);
        assertEquals(1, manager.pendingFrames(), "one nanosecond before the deadline the wait is still alive");
        LsfPacketOrderingManager.OrderingException failure = assertThrows(
                LsfPacketOrderingManager.OrderingException.class,
                () -> manager.checkTimeouts(t0 + timeoutNanos));
        assertTrue(failure.getMessage().contains("Dependency wait exceeded"));
        assertEquals(1, manager.pendingFrames(), "timeout fails closed; caller must reset the session");

        manager.reset();
        primeAll(manager);
        assertTrue(manager.submit(ref(StreamType.INTERACTION, 2),
                LsfFrameRef.encodeDependency(StreamType.REALTIME, 2), "i2-recovered", 0L).isEmpty());
        var delivered = manager.submit(ref(StreamType.REALTIME, 2), 0L, "r2-recovered", 1L);
        assertEquals(List.of("r2-recovered", "i2-recovered"),
                delivered.stream().map(LsfPacketOrderingManager.Delivered::payload).toList());
    }
}

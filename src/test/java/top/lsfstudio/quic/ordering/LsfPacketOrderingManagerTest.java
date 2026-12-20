package top.lsfstudio.quic.ordering;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfPacketOrderingManagerTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;

    private static LsfFrameRef ref(StreamType type, long seq) {
        return new LsfFrameRef(type, seq);
    }

    private static long dep(LsfFrameRef target) {
        return target.dependencyId();
    }

    private static List<LsfFrameRef> frames(List<LsfPacketOrderingManager.Delivered<String>> out) {
        return out.stream().map(LsfPacketOrderingManager.Delivered::frame).toList();
    }

    @Test
    void deliversSameStreamInOrderAndRejectsDuplicatesAndGaps() {
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(LIMITS);
        var first = manager.submit(ref(StreamType.CONTROL, 1), 0L, "login", 0L);
        assertEquals(List.of(ref(StreamType.CONTROL, 1)), frames(first));
        assertEquals("login", first.get(0).payload());
        assertEquals(2L, manager.expectedInbound(StreamType.CONTROL));
        var second = manager.submit(ref(StreamType.CONTROL, 2), 0L, "config", 1L);
        assertEquals(List.of(ref(StreamType.CONTROL, 2)), frames(second));

        assertThrows(LsfPacketOrderingManager.OrderingException.class,
                () -> manager.submit(ref(StreamType.CONTROL, 2), 0L, "duplicate", 2L));
        assertEquals(3L, manager.expectedInbound(StreamType.CONTROL), "duplicate must not advance expected");
        assertThrows(LsfPacketOrderingManager.OrderingException.class,
                () -> manager.submit(ref(StreamType.CONTROL, 5), 0L, "gap", 2L));
        assertEquals(3L, manager.expectedInbound(StreamType.CONTROL), "gap must not advance expected");
        assertEquals(0, manager.pendingFrames());
    }

    @Test
    void interactionWaitsForPositionUpdateAndLaterSameStreamFramesStayBehindIt() {
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(LIMITS);
        LsfFrameRef position = ref(StreamType.REALTIME, 1);
        LsfFrameRef interact1 = ref(StreamType.INTERACTION, 1);
        LsfFrameRef interact2 = ref(StreamType.INTERACTION, 2);

        assertEquals(List.of(), manager.submit(interact1, dep(position), "attack", 0L));
        assertEquals(List.of(), manager.submit(interact2, 0L, "use", 0L),
                "later S2 frame must not bypass its blocked head");
        assertEquals(2, manager.pendingFrames());
        assertEquals(2, manager.pendingForStream(StreamType.INTERACTION));
        assertEquals(3L, manager.expectedInbound(StreamType.INTERACTION));

        var released = manager.submit(position, 0L, "move", 1L);
        assertEquals(List.of(position, interact1, interact2), frames(released));
        assertEquals(List.of("move", "attack", "use"), released.stream().map(LsfPacketOrderingManager.Delivered::payload).toList());
        assertEquals(0, manager.pendingFrames());
        assertEquals(0, manager.dependencyTracker().pendingCount());
        assertEquals(3, manager.dependencyTracker().deliveredHistorySize(),
                "delivered targets/frames stay in bounded history; nothing remains pending");
    }

    @Test
    void alreadyDeliveredTargetReleasesImmediatelyAndCascadingTargetsReleaseInOrder() {
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(LIMITS);
        LsfFrameRef position = ref(StreamType.REALTIME, 1);
        assertEquals(List.of(position), frames(manager.submit(position, 0L, "move", 0L)));
        LsfFrameRef interaction = ref(StreamType.INTERACTION, 1);
        var immediate = manager.submit(interaction, dep(position), "attack", 1L);
        assertEquals(List.of(interaction), frames(immediate));

        LsfFrameRef a = ref(StreamType.REALTIME, 2);
        LsfFrameRef b = ref(StreamType.ENTITY, 1);
        LsfFrameRef c = ref(StreamType.INTERACTION, 2);
        assertEquals(List.of(), manager.submit(c, dep(b), "c", 2L)); // C arrives first, waits B
        assertEquals(List.of(), manager.submit(b, dep(a), "b", 2L)); // B waits A
        var cascade = manager.submit(a, 0L, "a", 2L);
        assertEquals(List.of(a, b, c), frames(cascade));
        assertEquals(List.of("a", "b", "c"), cascade.stream().map(LsfPacketOrderingManager.Delivered::payload).toList());
        assertEquals(0, manager.pendingFrames());
    }

    @Test
    void rejectsCrossStreamCyclesAndSameStreamFutureOrInvalidDependenciesBeforeAdvancingSequence() {
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(LIMITS);
        LsfFrameRef s1 = ref(StreamType.REALTIME, 1);
        LsfFrameRef s2 = ref(StreamType.INTERACTION, 1);
        assertEquals(List.of(), manager.submit(s1, dep(s2), "s1->s2", 0L));
        assertThrows(LsfPacketOrderingManager.OrderingException.class,
                () -> manager.submit(s2, dep(s1), "s2->s1 cycle", 1L));
        // Cycle registration happens while draining after sequence acceptance; a thrown
        // OrderingException means the caller must fail/reset the session, not keep using it.
        manager.reset();
        assertEquals(0, manager.pendingFrames());
        assertEquals(1L, manager.expectedInbound(StreamType.INTERACTION));

        LsfFrameRef current = ref(StreamType.INTERACTION, 1);
        LsfFrameRef future = ref(StreamType.INTERACTION, 2);
        assertThrows(LsfPacketOrderingManager.OrderingException.class,
                () -> manager.submit(current, dep(future), "future self-stream", 2L));
        assertEquals(1L, manager.expectedInbound(StreamType.INTERACTION));
        assertThrows(LsfPacketOrderingManager.OrderingException.class,
                () -> manager.submit(current, 5L << 29 | 1L, "bad ordinal", 2L));
        assertThrows(LsfPacketOrderingManager.OrderingException.class,
                () -> manager.submit(current, 1L << 29, "zero target sequence", 2L));
        assertEquals(1L, manager.expectedInbound(StreamType.INTERACTION));
    }

    @Test
    void pendingFrameLimitIsEnforcedAndResetClearsSequenceDependencyAndQueues() {
        ProtocolLimits tiny = new ProtocolLimits(LIMITS.maxFrameSize(), LIMITS.maxPacketSize(), 3,
                LIMITS.maxConnectionQueuedBytes(), LIMITS.maxStreamQueuedBytes(), LIMITS.maxDependencyWaitMs());
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(tiny);
        LsfFrameRef blocker = ref(StreamType.REALTIME, 1);
        assertEquals(List.of(), manager.submit(ref(StreamType.INTERACTION, 1), dep(blocker), "1", 0L));
        assertEquals(List.of(), manager.submit(ref(StreamType.INTERACTION, 2), 0L, "2", 0L));
        assertEquals(List.of(), manager.submit(ref(StreamType.INTERACTION, 3), 0L, "3", 0L));
        assertThrows(LsfPacketOrderingManager.OrderingException.class,
                () -> manager.submit(ref(StreamType.INTERACTION, 4), 0L, "4", 0L));
        assertEquals(3, manager.pendingFrames());
        assertEquals(4L, manager.expectedInbound(StreamType.INTERACTION), "limit rejection must not accept seq4 (expected is 4 after seq3)");
        manager.reset();
        assertEquals(0, manager.pendingFrames());
        assertEquals(1L, manager.expectedInbound(StreamType.INTERACTION));
        assertEquals(1L, manager.expectedInbound(StreamType.REALTIME));
        assertEquals(0, manager.dependencyTracker().pendingCount());
        var afterReset = manager.submit(ref(StreamType.INTERACTION, 1), 0L, "fresh", 1L);
        assertEquals(List.of(ref(StreamType.INTERACTION, 1)), frames(afterReset));
    }

    @Test
    void dependencyTimeoutFailsBoundedWaitInsteadOfHangingOrSilentDrop() {
        LsfDependencyTracker shortTracker = new LsfDependencyTracker(1_000_000L, 16, 16);
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(LIMITS, shortTracker);
        LsfFrameRef target = ref(StreamType.REALTIME, 1);
        LsfFrameRef waiting = ref(StreamType.INTERACTION, 1);
        assertEquals(List.of(), manager.submit(waiting, dep(target), "waiting", 1_000_000L));
        manager.checkTimeouts(1_999_999L);
        assertThrows(LsfPacketOrderingManager.OrderingException.class, () -> manager.checkTimeouts(2_000_000L));
        assertEquals(1, manager.pendingFrames());
        manager.reset();
        assertEquals(0, manager.pendingFrames());
        assertEquals(List.of(), manager.submit(waiting, dep(target), "waiting again", 3_000_000L));
        assertEquals(1, manager.pendingFrames());
    }
}
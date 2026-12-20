package top.lsfstudio.quic.ordering;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.lang.reflect.Field;
import java.util.EnumMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    @Test
    void deliveredHistoryEvictionDoesNotStrandReleasedWaitersInOtherStreams() {
        // Regression for Phase 3 review B1 probe 1: deliveredHistory cap=2, pending cap=16.
        LsfDependencyTracker tinyHistory = new LsfDependencyTracker(1_000_000_000L, 16, 2);
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(LIMITS, tinyHistory);
        LsfFrameRef target = ref(StreamType.CONTROL, 1);
        LsfFrameRef bulk = ref(StreamType.BULK, 1);
        LsfFrameRef realtime = ref(StreamType.REALTIME, 1);
        LsfFrameRef entity = ref(StreamType.ENTITY, 1);
        assertEquals(List.of(), manager.submit(bulk, dep(target), "bulk", 0L));
        assertEquals(List.of(), manager.submit(realtime, dep(target), "realtime", 0L));
        assertEquals(List.of(), manager.submit(entity, dep(target), "entity", 0L));

        var released = manager.submit(target, 0L, "control", 0L);
        assertEquals(List.of(target, realtime, entity, bulk), frames(released),
                "every waiter must still be delivered after the target is evicted from the bounded cache");
        assertEquals(0, manager.pendingFrames());
        assertEquals(0, manager.dependencyTracker().pendingCount());
        assertEquals(1L, manager.deliveredCount(StreamType.CONTROL));
        assertEquals(1L, manager.deliveredCount(StreamType.BULK));
        assertEquals(1L, manager.deliveredCount(StreamType.REALTIME));
        assertEquals(1L, manager.deliveredCount(StreamType.ENTITY));
        manager.checkTimeouts(1_100_000_000L); // must not throw: nothing is actually waiting
    }

    @Test
    void oldDeliveredTargetStillSatisfiesNonHeadWaiterAfterCacheEviction() {
        // Regression for Phase 3 review B1 probe 2: A is not head when T is delivered; by the time
        // A becomes head, T has been evicted from the tracker's bounded delivered cache.
        LsfDependencyTracker tinyHistory = new LsfDependencyTracker(1_000_000_000L, 64, 2);
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(LIMITS, tinyHistory);
        LsfFrameRef blocker = ref(StreamType.BULK, 1);
        LsfFrameRef waiter = ref(StreamType.BULK, 2);
        LsfFrameRef oldTarget = ref(StreamType.REALTIME, 1);
        LsfFrameRef laterTarget = ref(StreamType.ENTITY, 10);
        assertEquals(List.of(), manager.submit(blocker, dep(laterTarget), "blocked", 0L));
        assertEquals(List.of(), manager.submit(waiter, dep(oldTarget), "waiter", 0L),
                "second BULK frame queues behind the blocked head and is not registered yet");
        assertEquals(List.of(oldTarget), frames(manager.submit(oldTarget, 0L, "old target", 0L)));
        for (int i = 2; i <= 10; i++) {
            var out = manager.submit(ref(StreamType.REALTIME, i), 0L, "realtime " + i, 0L);
            assertEquals(1, out.size());
        }
        assertFalse(manager.dependencyTracker().isDelivered(oldTarget),
                "the bounded cache must really have evicted the old target before the waiter becomes head");
        for (int i = 1; i < 10; i++) {
            var out = manager.submit(ref(StreamType.ENTITY, i), 0L, "entity " + i, 0L);
            assertEquals(1, out.size());
        }
        var finalOut = manager.submit(laterTarget, 0L, "later target", 0L);
        assertEquals(List.of(laterTarget, blocker, waiter), frames(finalOut),
                "old target's delivered watermark, not the cache entry, must release the queued waiter");
        assertEquals(0, manager.pendingFrames());
        assertEquals(0, manager.dependencyTracker().pendingCount());
        assertEquals(2L, manager.deliveredCount(StreamType.BULK));
        manager.checkTimeouts(1_100_000_000L);
    }

    @Test
    void externallyCancelledTrackerWaitIsReRegisteredInsteadOfStrandingTheHead() {
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(LIMITS);
        LsfFrameRef target = ref(StreamType.ENTITY, 1);
        LsfFrameRef waiting = ref(StreamType.BULK, 1);
        assertEquals(List.of(), manager.submit(waiting, dep(target), "wait", 0L));
        assertTrue(manager.dependencyTracker().cancel(waiting));
        assertEquals(0, manager.dependencyTracker().pendingCount());
        // An unrelated delivery drains again and notices the tracker has no pending entry for
        // the still-blocked head; it must re-register instead of keeping registered=true forever.
        var unrelated = manager.submit(ref(StreamType.CONTROL, 1), 0L, "control", 0L);
        assertEquals(1, unrelated.size());
        assertEquals(1, manager.pendingFrames());
        assertTrue(manager.dependencyTracker().isWaiting(waiting));
        manager.checkTimeouts(200_000_000L); // less than default 250 ms wait
        var released = manager.submit(target, 0L, "target", 0L);
        assertEquals(List.of(target, waiting), frames(released));
        assertEquals(0, manager.pendingFrames());
    }

    @Test
    void dependencyTargetsAfterUint32WrapFailClosedAsAmbiguous() throws Exception {
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(LIMITS);
        Field counts = LsfPacketOrderingManager.class.getDeclaredField("deliveredCounts");
        counts.setAccessible(true);
        @SuppressWarnings("unchecked")
        EnumMap<StreamType, Long> deliveredCounts = (EnumMap<StreamType, Long>) counts.get(manager);
        // At delivered==0xFFFFFFFF the next CONTROL frame would start a new cycle; a 29-bit
        // dependency target can no longer distinguish old/current occurrences. Fail closed.
        LsfFrameRef frame = ref(StreamType.REALTIME, 1);
        long dependency = dep(ref(StreamType.CONTROL, 2));
        for (long deliveredAtWrapBoundary : new long[]{LsfFrameRef.MAX_SEQUENCE, (1L << 32) + 3L}) {
            manager.reset();
            deliveredCounts.put(StreamType.CONTROL, deliveredAtWrapBoundary);
            assertThrows(LsfPacketOrderingManager.OrderingException.class,
                    () -> manager.submit(frame, dependency, "ambiguous after wrap", 0L),
                    "29-bit dependency target cannot distinguish cycles at/after wrap; must fail closed");
        }
    }


    @Test
    void primeInboundStreamAlignsSequenceAndWatermarkToTwoSinceHandshakeConsumedOne() {
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(ProtocolLimits.PACKET_TRANSPORT);
        manager.primeInboundStream(StreamType.REALTIME, 2L);
        assertEquals(2L, manager.expectedInbound(StreamType.REALTIME));
        assertEquals(1L, manager.deliveredCount(StreamType.REALTIME),
                "handshake seq 1 is accounted for in the authoritative watermark");
        var released = manager.submit(ref(StreamType.REALTIME, 2), 0L, "first-data", 0L);
        assertEquals(1, released.size());
        assertEquals(2L, manager.deliveredCount(StreamType.REALTIME));
        assertThrows(LsfPacketOrderingManager.OrderingException.class,
                () -> manager.submit(ref(StreamType.REALTIME, 1), 0L, "handshake-replay", 0L));
    }

    @Test
    void primedRealtimeTargetSatisfiesDependentInteractionWithSequenceTwo() {
        LsfPacketOrderingManager<String> manager = new LsfPacketOrderingManager<>(ProtocolLimits.PACKET_TRANSPORT);
        manager.primeInboundStream(StreamType.REALTIME, 2L);
        manager.primeInboundStream(StreamType.INTERACTION, 2L);
        long dependency = LsfFrameRef.encodeDependency(StreamType.REALTIME, 2L);
        assertTrue(manager.submit(ref(StreamType.INTERACTION, 2), dependency, "interaction", 0L).isEmpty());
        var released = manager.submit(ref(StreamType.REALTIME, 2), 0L, "position", 0L);
        assertEquals(List.of("position", "interaction"), released.stream().map(d -> d.payload()).toList());
    }
}
package top.lsfstudio.quic.ordering;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfDependencyTrackerTest {
    private static final long TIMEOUT = 1_000_000_000L;

    private static LsfFrameRef ref(StreamType type, long seq) {
        return new LsfFrameRef(type, seq);
    }

    private static long dep(LsfFrameRef target) {
        return target.dependencyId();
    }

    @Test
    void waitsThenReleasesWaitersInCascadeWhenTargetsAreSatisfied() {
        LsfDependencyTracker tracker = new LsfDependencyTracker(TIMEOUT, 16, 16);
        LsfFrameRef target = ref(StreamType.REALTIME, 2);
        LsfFrameRef a = ref(StreamType.INTERACTION, 2);
        LsfFrameRef b = ref(StreamType.ENTITY, 2);
        assertEquals(LsfDependencyTracker.Registration.WAITED, tracker.await(a, dep(target), 0L));
        assertEquals(LsfDependencyTracker.Registration.WAITED, tracker.await(b, dep(a), 0L));
        assertEquals(2, tracker.pendingCount());
        assertTrue(tracker.isWaiting(a));
        assertTrue(tracker.isWaiting(b));

        assertEquals(List.of(a), tracker.satisfy(target, 100L));
        assertEquals(1, tracker.pendingCount(), "B still waits for A to be delivered");
        assertFalse(tracker.isWaiting(a));
        assertTrue(tracker.isWaiting(b));
        assertTrue(tracker.isSatisfied(dep(target)));
        assertEquals(List.of(b), tracker.satisfy(a, 200L));
        assertEquals(0, tracker.pendingCount());
        assertTrue(tracker.isSatisfied(dep(a)));
        assertTrue(tracker.isDelivered(target));
        assertEquals(LsfDependencyTracker.Registration.READY, tracker.await(ref(StreamType.BULK, 2), dep(target), 300L));
        assertEquals(0, tracker.pendingCount());
        assertTrue(tracker.isSatisfied(0L));
    }

    @Test
    void rejectsInvalidSelfDuplicateAndCyclicDependenciesWithoutAddingWaiters() {
        LsfDependencyTracker tracker = new LsfDependencyTracker(TIMEOUT, 16, 16);
        LsfFrameRef target = ref(StreamType.REALTIME, 2);
        LsfFrameRef a = ref(StreamType.INTERACTION, 2);
        LsfFrameRef b = ref(StreamType.ENTITY, 2);
        assertThrows(IllegalArgumentException.class, () -> tracker.await(a, a.dependencyId(), 0L));
        assertThrows(IllegalArgumentException.class, () -> tracker.await(a, 1L << 29, 0L)); // sequence 0
        assertThrows(IllegalArgumentException.class, () -> tracker.await(a, 5L << 29 | 1L, 0L)); // stream ordinal 5
        assertEquals(LsfDependencyTracker.Registration.WAITED, tracker.await(a, dep(b), 0L));
        assertThrows(IllegalArgumentException.class, () -> tracker.await(a, dep(b), 1L), "duplicate wait");
        assertThrows(IllegalArgumentException.class, () -> tracker.await(b, dep(a), 1L), "cycle B->A->B");
        assertEquals(1, tracker.pendingCount(), "failed cycle registration must not add B");
        assertTrue(tracker.isWaiting(a));
        assertFalse(tracker.isWaiting(b));
        assertEquals(List.of(a), tracker.satisfy(b, 2L));
        assertEquals(0, tracker.pendingCount());
    }

    @Test
    void timeoutExpiresPendingWaitersAndLimitRejectsNewWaiters() {
        LsfDependencyTracker tracker = new LsfDependencyTracker(100L, 2, 8);
        LsfFrameRef target1 = ref(StreamType.REALTIME, 2);
        LsfFrameRef target2 = ref(StreamType.REALTIME, 3);
        LsfFrameRef a = ref(StreamType.INTERACTION, 2);
        LsfFrameRef b = ref(StreamType.BULK, 2);
        LsfFrameRef c = ref(StreamType.ENTITY, 2);
        assertEquals(LsfDependencyTracker.Registration.WAITED, tracker.await(a, dep(target1), 1000L));
        assertEquals(LsfDependencyTracker.Registration.WAITED, tracker.await(b, dep(target2), 1000L));
        assertThrows(IllegalStateException.class, () -> tracker.await(c, dep(target1), 1000L));
        assertEquals(2, tracker.pendingCount());
        assertTrue(tracker.expire(1099L).isEmpty());
        assertEquals(2, tracker.pendingCount());
        assertEquals(List.of(a, b), tracker.expire(1100L));
        assertEquals(0, tracker.pendingCount());
        assertFalse(tracker.isWaiting(a));
        assertEquals(LsfDependencyTracker.Registration.WAITED, tracker.await(a, dep(target1), 2000L));
        assertTrue(tracker.cancel(a));
        assertFalse(tracker.cancel(a));
        assertEquals(0, tracker.pendingCount());
        assertEquals(LsfDependencyTracker.Registration.READY, tracker.await(a, 0L, 2000L));
        assertEquals(0, tracker.pendingCount());
    }

    @Test
    void deliveredHistoryIsBoundedAndResetIsolatesConnections() {
        LsfDependencyTracker tracker = new LsfDependencyTracker(TIMEOUT, 16, 2);
        LsfFrameRef first = ref(StreamType.CONTROL, 2);
        LsfFrameRef second = ref(StreamType.CONTROL, 3);
        LsfFrameRef third = ref(StreamType.CONTROL, 4);
        LsfFrameRef waiter = ref(StreamType.BULK, 2);
        tracker.satisfy(first, 0L);
        tracker.satisfy(second, 0L);
        tracker.satisfy(third, 0L);
        assertEquals(2, tracker.deliveredHistorySize());
        assertTrue(tracker.isDelivered(third));
        assertFalse(tracker.isDelivered(first), "oldest delivered target must be evicted from bounded history");
        assertEquals(LsfDependencyTracker.Registration.READY, tracker.await(waiter, dep(third), 1L),
                "a still-retained delivered target satisfies immediately");
        tracker.reset();
        assertEquals(0, tracker.pendingCount());
        assertEquals(0, tracker.deliveredHistorySize());
        assertFalse(tracker.isWaiting(waiter));
        assertFalse(tracker.isDelivered(third));
        assertEquals(LsfDependencyTracker.Registration.WAITED, tracker.await(waiter, dep(third), 2L));
    }

    @Test
    void constructorsRejectNonPositiveBounds() {
        assertThrows(IllegalArgumentException.class, () -> new LsfDependencyTracker(0L, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new LsfDependencyTracker(1L, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new LsfDependencyTracker(1L, 1, 0));
    }
}
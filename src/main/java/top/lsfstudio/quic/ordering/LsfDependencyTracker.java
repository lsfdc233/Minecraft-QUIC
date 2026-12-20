package top.lsfstudio.quic.ordering;

import top.lsfstudio.quic.protocol.v2.ProtocolLimits;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Bounded cross-stream dependency state. A pending frame names one earlier frame via its
 * Dependency uint32. await() either sees the target already delivered (READY) or stores the
 * waiter (WAITED). satisfy(target) records delivery and removes all waiters on that target from
 * pending state, returning them as ready. Waiters must then be delivered by the caller, which
 * marks them delivered in turn (allowing cascades). Waiting is bounded by timeout, pending count
 * and delivered-target history. Invalid targets, self-dependencies, cycles and overflow throw
 * immediately; expired waiters are returned by expire(now).
 */
public final class LsfDependencyTracker {
    public enum Registration { READY, WAITED }

    private record PendingDependency(LsfFrameRef target, long registeredAtNanos) {
    }

    private final long timeoutNanos;
    private final int maxPendingFrames;
    private final int maxDeliveredHistory;
    private final LinkedHashMap<LsfFrameRef, PendingDependency> pending = new LinkedHashMap<>();
    private final LinkedHashMap<LsfFrameRef, LinkedHashSet<LsfFrameRef>> waitersByTarget = new LinkedHashMap<>();
    private final LinkedHashSet<LsfFrameRef> deliveredHistory = new LinkedHashSet<>();

    public LsfDependencyTracker(ProtocolLimits limits) {
        this(Math.multiplyExact(Objects.requireNonNull(limits, "limits").maxDependencyWaitMs(), 1_000_000L),
                limits.maxPendingFrames(), limits.maxPendingFrames());
    }

    public LsfDependencyTracker(long timeoutNanos, int maxPendingFrames, int maxDeliveredHistory) {
        if (timeoutNanos <= 0) {
            throw new IllegalArgumentException("timeoutNanos must be positive: " + timeoutNanos);
        }
        if (maxPendingFrames <= 0) {
            throw new IllegalArgumentException("maxPendingFrames must be positive: " + maxPendingFrames);
        }
        if (maxDeliveredHistory <= 0) {
            throw new IllegalArgumentException("maxDeliveredHistory must be positive: " + maxDeliveredHistory);
        }
        this.timeoutNanos = timeoutNanos;
        this.maxPendingFrames = maxPendingFrames;
        this.maxDeliveredHistory = maxDeliveredHistory;
    }

    public long timeoutNanos() {
        return timeoutNanos;
    }

    public int maxPendingFrames() {
        return maxPendingFrames;
    }

    public int maxDeliveredHistory() {
        return maxDeliveredHistory;
    }

    public synchronized boolean isDelivered(LsfFrameRef target) {
        return deliveredHistory.contains(Objects.requireNonNull(target, "target"));
    }

    /** True for dependency==0 or when its target is still in the bounded delivered history. */
    public synchronized boolean isSatisfied(long dependency) {
        if (dependency == 0L) {
            return true;
        }
        return isDelivered(LsfFrameRef.fromDependency(dependency));
    }

    public synchronized boolean isWaiting(LsfFrameRef frame) {
        return pending.containsKey(Objects.requireNonNull(frame, "frame"));
    }

    /**
     * Registers a frame's one dependency. Returns READY when no wait is needed (target already
     * delivered, or dependency==0); WAITED when stored. Does not mutate state on failure.
     */
    public synchronized Registration await(LsfFrameRef frame, long dependency, long nowNanos) {
        Objects.requireNonNull(frame, "frame");
        if (dependency == 0L) {
            return Registration.READY;
        }
        LsfFrameRef target = LsfFrameRef.fromDependency(dependency);
        if (target.equals(frame)) {
            throw new IllegalArgumentException("frame cannot depend on itself: " + frame);
        }
        if (pending.containsKey(frame)) {
            throw new IllegalArgumentException("frame is already waiting: " + frame);
        }
        if (deliveredHistory.contains(target)) {
            return Registration.READY;
        }
        LsfFrameRef cursor = target;
        while (cursor != null) {
            if (cursor.equals(frame)) {
                throw new IllegalArgumentException("dependency cycle involving " + frame + " -> " + target);
            }
            PendingDependency next = pending.get(cursor);
            cursor = next == null ? null : next.target();
        }
        if (pending.size() >= maxPendingFrames) {
            throw new IllegalStateException("dependency wait limit exceeded: " + maxPendingFrames);
        }
        pending.put(frame, new PendingDependency(target, nowNanos));
        waitersByTarget.computeIfAbsent(target, ignored -> new LinkedHashSet<>()).add(frame);
        return Registration.WAITED;
    }

    /**
     * Records a delivered frame and returns dependencies that became ready because of it.
     * The returned frames are no longer pending; the caller is responsible for delivering
     * each and calling satisfy on them (which is how cascades complete).
     */
    public synchronized List<LsfFrameRef> satisfy(LsfFrameRef frame, long nowNanos) {
        Objects.requireNonNull(frame, "frame");
        deliveredHistory.add(frame);
        trimDeliveredHistory();
        PendingDependency own = pending.remove(frame);
        if (own != null) {
            LinkedHashSet<LsfFrameRef> sameTarget = waitersByTarget.get(own.target());
            if (sameTarget != null) {
                sameTarget.remove(frame);
                if (sameTarget.isEmpty()) {
                    waitersByTarget.remove(own.target());
                }
            }
        }
        LinkedHashSet<LsfFrameRef> readySet = waitersByTarget.remove(frame);
        if (readySet == null || readySet.isEmpty()) {
            return List.of();
        }
        List<LsfFrameRef> ready = new ArrayList<>(readySet.size());
        for (LsfFrameRef waiter : readySet) {
            pending.remove(waiter);
            ready.add(waiter);
        }
        return List.copyOf(ready);
    }

    /** Removes and returns all pending waiters whose dependency wait exceeded timeoutNanos. */
    public synchronized List<LsfFrameRef> expire(long nowNanos) {
        List<LsfFrameRef> expired = new ArrayList<>();
        Iterator<Map.Entry<LsfFrameRef, PendingDependency>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<LsfFrameRef, PendingDependency> entry = it.next();
            long waited = nowNanos - entry.getValue().registeredAtNanos();
            if (waited >= timeoutNanos) {
                it.remove();
                LinkedHashSet<LsfFrameRef> sameTarget = waitersByTarget.get(entry.getValue().target());
                if (sameTarget != null) {
                    sameTarget.remove(entry.getKey());
                    if (sameTarget.isEmpty()) {
                        waitersByTarget.remove(entry.getValue().target());
                    }
                }
                expired.add(entry.getKey());
            }
        }
        return List.copyOf(expired);
    }

    /** Cancels one pending dependency wait without delivering or failing the frame. */
    public synchronized boolean cancel(LsfFrameRef frame) {
        Objects.requireNonNull(frame, "frame");
        PendingDependency removed = pending.remove(frame);
        if (removed == null) {
            return false;
        }
        LinkedHashSet<LsfFrameRef> sameTarget = waitersByTarget.get(removed.target());
        if (sameTarget != null) {
            sameTarget.remove(frame);
            if (sameTarget.isEmpty()) {
                waitersByTarget.remove(removed.target());
            }
        }
        return true;
    }

    public synchronized int pendingCount() {
        return pending.size();
    }

    public synchronized int deliveredHistorySize() {
        return deliveredHistory.size();
    }

    /** Whole-connection reset on reconnect: drop all waits and delivered-target history. */
    public synchronized void reset() {
        pending.clear();
        waitersByTarget.clear();
        deliveredHistory.clear();
    }

    private void trimDeliveredHistory() {
        if (deliveredHistory.size() <= maxDeliveredHistory) {
            return;
        }
        Iterator<LsfFrameRef> it = deliveredHistory.iterator();
        while (deliveredHistory.size() > maxDeliveredHistory && it.hasNext()) {
            LsfFrameRef oldest = it.next();
            // Do not evict targets that are still actively awaited; pendingCount is bounded.
            if (!waitersByTarget.containsKey(oldest)) {
                it.remove();
            }
        }
    }
}

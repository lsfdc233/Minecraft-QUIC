package top.lsfstudio.quic.coalescing;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;

/**
 * Pure pre-sequence coalescing staging buffer. It only ever replaces the MOST RECENT pending
 * packet of the same stream (the tail), and only when LsfCoalescingPolicy matches its exact
 * registered semantic snapshot. Therefore no queued frame crosses an intervening operation
 * or is reordered, and every non-whitelisted/one-shot packet is appended and retained.
 *
 * <p>This is deliberately not wired to Frame sequence assignment yet: integration must drain
 * this buffer BEFORE assigning per-stream Frame sequences, otherwise dropping an already-
 * sequenced frame would create a sequence gap. Packets leave here only via poll() (unsent ->
 * sent); they cannot be coalesced after poll().</p>
 */
public final class LsfPacketCoalescer<T> {
    public enum OfferOutcome { APPENDED, REPLACED }

    private final LsfCoalescingPolicy policy;
    private final EnumMap<StreamType, ArrayDeque<LsfPendingPacket<T>>> queues = new EnumMap<>(StreamType.class);

    public LsfPacketCoalescer(LsfCoalescingPolicy policy) {
        this.policy = Objects.requireNonNull(policy, "policy");
        for (StreamType type : StreamType.values()) {
            queues.put(type, new ArrayDeque<>());
        }
    }

    public LsfCoalescingPolicy policy() {
        return policy;
    }

    /**
     * Offers an unsent local packet. REPLACED means it replaced the stream's previous tail
     * snapshot (same semantic slot); APPENDED means nothing was dropped and it is queued as a
     * new pending packet (which is always the case for unregistered/forbidden operations).
     */
    public synchronized OfferOutcome offer(LsfPacketDescriptor descriptor, T payload, long nowNanos) {
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(payload, "payload");
        if (nowNanos < 0) {
            throw new IllegalArgumentException("nowNanos must be non-negative: " + nowNanos);
        }
        ArrayDeque<LsfPendingPacket<T>> queue = queues.get(descriptor.streamType());
        LsfPendingPacket<T> tail = queue.peekLast();
        if (tail != null && policy.canCoalesce(tail.descriptor(), descriptor)) {
            queue.pollLast();
            queue.addLast(new LsfPendingPacket<>(descriptor, payload, nowNanos));
            return OfferOutcome.REPLACED;
        }
        queue.addLast(new LsfPendingPacket<>(descriptor, payload, nowNanos));
        return OfferOutcome.APPENDED;
    }

    /** Read-only oldest-to-newest snapshot of the unsent staging queue for one stream. */
    public synchronized List<LsfPendingPacket<T>> pending(StreamType type) {
        return List.copyOf(new ArrayList<>(queues.get(Objects.requireNonNull(type, "type"))));
    }

    public synchronized LsfPendingPacket<T> peekTail(StreamType type) {
        return queues.get(Objects.requireNonNull(type, "type")).peekLast();
    }

    /** Removes the oldest pending packet; once polled it can never be coalesced again. */
    public synchronized LsfPendingPacket<T> poll(StreamType type) {
        return queues.get(Objects.requireNonNull(type, "type")).pollFirst();
    }

    public synchronized int pendingCount(StreamType type) {
        return queues.get(Objects.requireNonNull(type, "type")).size();
    }

    public synchronized int totalPending() {
        int total = 0;
        for (ArrayDeque<LsfPendingPacket<T>> queue : queues.values()) {
            total += queue.size();
        }
        return total;
    }

    public synchronized void reset() {
        for (ArrayDeque<LsfPendingPacket<T>> queue : queues.values()) {
            queue.clear();
        }
    }
}

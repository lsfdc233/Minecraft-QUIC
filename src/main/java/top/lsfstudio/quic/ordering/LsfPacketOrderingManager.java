package top.lsfstudio.quic.ordering;

import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;

/**
 * Receiver-side pure ordering core for Phase 3. It accepts per-stream inbound frames in
 * sequence order (QUIC guarantees that within a stream), validates dependency references,
 * holds frames whose cross-stream dependency is not yet satisfied and releases each stream's
 * frames strictly in sequence order. It never dispatches payloads itself: submit() returns
 * only the payloads that are safe to execute in delivery order. Timeouts/failures throw
 * OrderingException so the caller can close the session instead of waiting forever or
 * silently dropping a required frame.
 *
 * <p>A frame's Dependency can name any earlier frame of the same direction; same-stream
 * targets must have a smaller sequence. The Dependency field is packed by LsfFrameRef.
 * The manager is generic over the payload type; sequencing itself uses LsfFrameRef.</p>
 */
public final class LsfPacketOrderingManager<T> {
    public record Delivered<T>(LsfFrameRef frame, long dependency, T payload) {
    }

    public static final class OrderingException extends RuntimeException {
        public OrderingException(String message) {
            super(message);
        }

        public OrderingException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class Pending<T> {
        final LsfFrameRef frame;
        final long dependency;
        final T payload;
        boolean registered;

        Pending(LsfFrameRef frame, long dependency, T payload) {
            this.frame = frame;
            this.dependency = dependency;
            this.payload = payload;
        }
    }

    private final int maxPendingFrames;
    private final LsfSequenceTracker sequences = new LsfSequenceTracker();
    private final LsfDependencyTracker dependencies;
    private final EnumMap<StreamType, ArrayDeque<Pending<T>>> queues = new EnumMap<>(StreamType.class);
    private int pendingFrames;

    public LsfPacketOrderingManager(ProtocolLimits limits) {
        this(limits, new LsfDependencyTracker(limits));
    }

    public LsfPacketOrderingManager(ProtocolLimits limits, LsfDependencyTracker dependencies) {
        Objects.requireNonNull(limits, "limits");
        this.dependencies = Objects.requireNonNull(dependencies, "dependencies");
        this.maxPendingFrames = limits.maxPendingFrames();
        for (StreamType type : StreamType.values()) {
            queues.put(type, new ArrayDeque<>());
        }
    }

    /**
     * Accepts one inbound frame and returns all payloads that can now be delivered, in order.
     * A non-empty list may contain frames of several streams released by this submission.
     * Throws OrderingException for duplicate/gap sequence, invalid dependency, cycle, pending
     * limit or dependency timeout; on any throw the caller must fail/reset the session.
     */
    public synchronized List<Delivered<T>> submit(LsfFrameRef frame, long dependency, T payload, long nowNanos) {
        Objects.requireNonNull(frame, "frame");
        // Validate dependency syntax and same-stream ordering before advancing any sequence state.
        if (dependency != 0L) {
            LsfFrameRef target;
            try {
                target = LsfFrameRef.fromDependency(dependency);
            } catch (IllegalArgumentException e) {
                throw new OrderingException("Invalid dependency for " + frame + ": " + e.getMessage(), e);
            }
            if (target.streamType() == frame.streamType() && target.sequence() >= frame.sequence()) {
                throw new OrderingException("Frame " + frame + " may not depend on same-stream target "
                        + target + " at or after its own sequence", null);
            }
        }
        if (pendingFrames >= maxPendingFrames) {
            throw new OrderingException("Pending frame limit exceeded: " + maxPendingFrames, null);
        }
        StreamType type = frame.streamType();
        long expected = sequences.expectedInbound(type);
        LsfSequenceTracker.InboundResult accepted = sequences.acceptInbound(type, frame.sequence());
        if (accepted != LsfSequenceTracker.InboundResult.ACCEPTED) {
            throw new OrderingException("Inbound sequence rejected for " + frame + ": got "
                    + frame.sequence() + ", expected " + expected + " (" + accepted + ")", null);
        }
        queues.get(type).addLast(new Pending<>(frame, dependency, payload));
        pendingFrames++;
        return drain(nowNanos);
    }

    /** Checks all currently waiting dependencies for timeout; throws if any expired. */
    public synchronized void checkTimeouts(long nowNanos) {
        List<LsfFrameRef> expired = dependencies.expire(nowNanos);
        if (!expired.isEmpty()) {
            throw new OrderingException("Dependency wait exceeded " + dependencies.timeoutNanos()
                    + " ns for " + expired, null);
        }
    }

    /** Whole-connection reset on reconnect: sequence expectations, waits, history and queues. */
    public synchronized void reset() {
        for (ArrayDeque<Pending<T>> queue : queues.values()) {
            queue.clear();
        }
        pendingFrames = 0;
        sequences.reconnect();
        dependencies.reset();
    }

    public synchronized long expectedInbound(StreamType type) {
        return sequences.expectedInbound(type);
    }

    public synchronized int pendingFrames() {
        return pendingFrames;
    }

    public synchronized int pendingForStream(StreamType type) {
        return queues.get(type).size();
    }

    public LsfDependencyTracker dependencyTracker() {
        return dependencies;
    }

    public LsfSequenceTracker sequenceTracker() {
        return sequences;
    }

    private List<Delivered<T>> drain(long nowNanos) {
        List<Delivered<T>> delivered = new ArrayList<>();
        boolean progress = true;
        while (progress) {
            progress = false;
            for (StreamType type : StreamType.values()) {
                ArrayDeque<Pending<T>> queue = queues.get(type);
                while (true) {
                    Pending<T> head = queue.peekFirst();
                    if (head == null) {
                        break;
                    }
                    boolean satisfied;
                    try {
                        satisfied = dependencies.isSatisfied(head.dependency);
                    } catch (IllegalArgumentException e) {
                        throw new OrderingException("Invalid dependency for " + head.frame + ": " + e.getMessage(), e);
                    }
                    if (!satisfied) {
                        if (head.registered) {
                            break; // waiting for its registered target to be delivered
                        }
                        LsfDependencyTracker.Registration registration;
                        try {
                            registration = dependencies.await(head.frame, head.dependency, nowNanos);
                        } catch (IllegalArgumentException | IllegalStateException e) {
                            throw new OrderingException("Dependency registration failed for " + head.frame
                                    + ": " + e.getMessage(), e);
                        }
                        if (registration == LsfDependencyTracker.Registration.WAITED) {
                            head.registered = true;
                            break;
                        }
                        // READY: the target was already delivered; fall through and deliver the head.
                    }
                    queue.pollFirst();
                    pendingFrames--;
                    try {
                        dependencies.satisfy(head.frame, nowNanos);
                    } catch (RuntimeException e) {
                        throw new OrderingException("Dependency completion failed for " + head.frame + ": " + e.getMessage(), e);
                    }
                    delivered.add(new Delivered<>(head.frame, head.dependency, head.payload));
                    progress = true;
                }
            }
        }
        checkTimeouts(nowNanos);
        return List.copyOf(delivered);
    }
}

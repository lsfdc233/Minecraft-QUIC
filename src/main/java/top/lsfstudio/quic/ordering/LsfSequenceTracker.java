package top.lsfstudio.quic.ordering;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.EnumMap;
import java.util.Objects;

/**
 * Per-stream, per-direction sequence state. OUTBOUND reserves the next sender sequence;
 * INBOUND validates one receiver expectation. They are fully independent and wrap from
 * 0xFFFFFFFF back to 1 (0 is never a valid sequence). Acceptance advances state only on
 * ACCEPTED; duplicates and gaps leave state untouched so the caller can fail the session.
 */
public final class LsfSequenceTracker {
    public enum Direction { OUTBOUND, INBOUND }
    public enum InboundResult { ACCEPTED, DUPLICATE, OUT_OF_ORDER, INVALID_SEQUENCE }

    private final EnumMap<StreamType, EnumMap<Direction, Long>> next = new EnumMap<>(StreamType.class);

    public LsfSequenceTracker() {
        resetAll();
    }

    public synchronized long nextOutbound(StreamType type) {
        return get(type, Direction.OUTBOUND);
    }

    /** Returns the sequence to put in the next outbound frame and advances to its successor. */
    public synchronized long reserveOutbound(StreamType type) {
        long current = get(type, Direction.OUTBOUND);
        next.get(type).put(Direction.OUTBOUND, successor(current));
        return current;
    }

    public synchronized long expectedInbound(StreamType type) {
        return get(type, Direction.INBOUND);
    }

    /** Validates an inbound sequence against the expected value; advances only on ACCEPTED. */
    public synchronized InboundResult acceptInbound(StreamType type, long sequence) {
        Objects.requireNonNull(type, "type");
        if (sequence < 1L || sequence > LsfFrameRef.MAX_SEQUENCE) {
            return InboundResult.INVALID_SEQUENCE;
        }
        long expected = get(type, Direction.INBOUND);
        if (sequence == expected) {
            next.get(type).put(Direction.INBOUND, successor(expected));
            return InboundResult.ACCEPTED;
        }
        return sequence < expected ? InboundResult.DUPLICATE : InboundResult.OUT_OF_ORDER;
    }

    public synchronized void resetAll() {
        for (StreamType type : StreamType.values()) {
            EnumMap<Direction, Long> directions = new EnumMap<>(Direction.class);
            directions.put(Direction.OUTBOUND, 1L);
            directions.put(Direction.INBOUND, 1L);
            next.put(type, directions);
        }
    }

    /** Reset both directions of one stream (e.g. one logical stream closed/recreated). */
    public synchronized void reset(StreamType type) {
        Objects.requireNonNull(type, "type");
        next.get(type).put(Direction.OUTBOUND, 1L);
        next.get(type).put(Direction.INBOUND, 1L);
    }

    /** Replace one direction's next sequence (tests / stream reset with explicit initial value). */
    public synchronized void setNext(StreamType type, Direction direction, long nextSequence) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(direction, "direction");
        if (nextSequence < 1L || nextSequence > LsfFrameRef.MAX_SEQUENCE) {
            throw new IllegalArgumentException("nextSequence must be in 1..0xFFFFFFFF: " + nextSequence);
        }
        next.get(type).put(direction, nextSequence);
    }

    /** Whole-connection reset on reconnect: all streams and both directions go back to 1. */
    public synchronized void reconnect() {
        resetAll();
    }

    private long get(StreamType type, Direction direction) {
        Objects.requireNonNull(type, "type");
        return next.get(type).get(direction);
    }

    private static long successor(long sequence) {
        return sequence == LsfFrameRef.MAX_SEQUENCE ? 1L : sequence + 1L;
    }
}
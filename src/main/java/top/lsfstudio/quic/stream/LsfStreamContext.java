package top.lsfstudio.quic.stream;

import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Per logical QUIC stream state and independent per-direction Frame sequences. */
public final class LsfStreamContext {
    public enum State {
        NEW,
        INITIALIZING,
        OPEN,
        REJECTED,
        CLOSED
    }

    private final StreamType streamType;
    private final int priority;
    private final AtomicReference<State> state = new AtomicReference<>(State.NEW);
    private final AtomicLong nextOutboundSequence = new AtomicLong(1L);
    private final AtomicLong expectedInboundSequence = new AtomicLong(1L);
    private final AtomicLong outboundDataFrames = new AtomicLong();
    private final AtomicLong inboundDataFrames = new AtomicLong();
    private final AtomicLong outboundDataBytes = new AtomicLong();
    private final AtomicLong inboundDataBytes = new AtomicLong();

    LsfStreamContext(StreamType streamType) {
        this.streamType = Objects.requireNonNull(streamType, "streamType");
        this.priority = streamType.defaultPriority();
    }

    public StreamType streamType() {
        return streamType;
    }

    /** Fixed 2D priority for this stream type (0 = highest, 3 = lowest). */
    public int priority() {
        return priority;
    }

    public State state() {
        return state.get();
    }

    public boolean isOpen() {
        return state.get() == State.OPEN;
    }

    public boolean isTerminal() {
        State current = state.get();
        return current == State.CLOSED || current == State.REJECTED;
    }

    /** Reserves the next outbound sequence for this stream. Handshake has already consumed 1. */
    public long allocateOutboundSequence() {
        ensureSequenceUsable();
        while (true) {
            long current = nextOutboundSequence.get();
            long next = current == Frame.MAX_UINT32 ? 1L : current + 1L;
            if (nextOutboundSequence.compareAndSet(current, next)) {
                return current;
            }
        }
    }

    /** Checks the next inbound sequence for this stream; a mismatch never advances the expectation. */
    public boolean acceptInboundSequence(long sequence) {
        ensureSequenceUsable();
        while (true) {
            long expected = expectedInboundSequence.get();
            if (sequence != expected) {
                return false;
            }
            long next = expected == Frame.MAX_UINT32 ? 1L : expected + 1L;
            if (expectedInboundSequence.compareAndSet(expected, next)) {
                return true;
            }
        }
    }

    public long expectedInboundSequence() {
        return expectedInboundSequence.get();
    }

    /** Diagnostic counters: data frames after the StreamInit handshake only. */
    public void recordOutboundDataFrame(int payloadBytes) {
        outboundDataFrames.incrementAndGet();
        outboundDataBytes.addAndGet(Math.max(0, payloadBytes));
    }

    public void recordInboundDataFrame(int payloadBytes) {
        inboundDataFrames.incrementAndGet();
        inboundDataBytes.addAndGet(Math.max(0, payloadBytes));
    }

    public long outboundDataFrames() {
        return outboundDataFrames.get();
    }

    public long inboundDataFrames() {
        return inboundDataFrames.get();
    }

    public long outboundDataBytes() {
        return outboundDataBytes.get();
    }

    public long inboundDataBytes() {
        return inboundDataBytes.get();
    }

    private void ensureSequenceUsable() {
        State current = state.get();
        if (current != State.INITIALIZING && current != State.OPEN) {
            throw new IllegalStateException("Stream " + streamType + " cannot use sequences in state " + current);
        }
    }

    void markInitializing() {
        if (!state.compareAndSet(State.NEW, State.INITIALIZING)) {
            throw new IllegalStateException("Stream " + streamType + " cannot initialize from " + state.get());
        }
    }

    void markOpen() {
        if (!state.compareAndSet(State.INITIALIZING, State.OPEN)) {
            throw new IllegalStateException("Stream " + streamType + " cannot open from " + state.get());
        }
    }

    void markRejected() {
        State current = state.get();
        if (current != State.NEW && current != State.INITIALIZING) {
            throw new IllegalStateException("Stream " + streamType + " cannot be rejected from " + current);
        }
        state.set(State.REJECTED);
    }

    /** Closes this stream only; manager/lifecycle policy decides whether other streams follow. */
    public void close() {
        state.set(State.CLOSED);
    }

    @Override
    public String toString() {
        return "LsfStreamContext[" + streamType + ", state=" + state.get()
                + ", nextOutbound=" + nextOutboundSequence.get()
                + ", expectedInbound=" + expectedInboundSequence.get() + ']';
    }
}
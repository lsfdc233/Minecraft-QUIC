package top.lsfstudio.quic.protocol.v2;

import java.util.Arrays;
import java.util.Objects;

/** Immutable wire-level frame value. Field ranges are validated at construction. */
public record Frame(
        FrameType frameType,
        int flags,
        StreamType streamType,
        int priority,
        long sequence,
        long dependency,
        int packetId,
        byte[] payload
) {
    public static final int MAX_PRIORITY = 3;
    public static final long MAX_UINT32 = 0xFFFF_FFFFL;
    public static final long DEPENDENCY_NONE = 0L;
    public static final int SEQUENCE_START = 1;

    public Frame {
        Objects.requireNonNull(frameType, "frameType");
        Objects.requireNonNull(streamType, "streamType");
        Objects.requireNonNull(payload, "payload");
        if (flags != 0) {
            throw new IllegalArgumentException("No v2 frame flags are defined; flags must be 0");
        }
        if (priority < 0 || priority > MAX_PRIORITY) {
            throw new IllegalArgumentException("priority must be in 0..3, got " + priority);
        }
        if (sequence < SEQUENCE_START || sequence > MAX_UINT32) {
            throw new IllegalArgumentException("sequence must be in 1..0xFFFFFFFF, got " + sequence);
        }
        if (dependency < 0 || dependency > MAX_UINT32) {
            throw new IllegalArgumentException("dependency must be 0 or a uint32, got " + dependency);
        }
        if (packetId < 0) {
            throw new IllegalArgumentException("packetId must be non-negative, got " + packetId);
        }
        payload = payload.clone();
    }

    @Override
    public byte[] payload() {
        return payload.clone();
    }

    public boolean hasDependency() {
        return dependency != DEPENDENCY_NONE;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Frame that)) {
            return false;
        }
        return flags == that.flags
                && streamType == that.streamType
                && priority == that.priority
                && sequence == that.sequence
                && dependency == that.dependency
                && packetId == that.packetId
                && frameType == that.frameType
                && Arrays.equals(payload, that.payload);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(frameType, flags, streamType, priority, sequence, dependency, packetId);
        return 31 * result + Arrays.hashCode(payload);
    }

    @Override
    public String toString() {
        return "Frame[" + frameType + ", stream=" + streamType + ", priority=" + priority
                + ", seq=" + sequence + ", dep=" + dependency + ", packetId=" + packetId
                + ", payloadBytes=" + payload.length + ']';
    }
}

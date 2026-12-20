package top.lsfstudio.quic.protocol.v2;

import java.util.Arrays;
import java.util.Objects;

/**
 * Application-level view of a decoded frame that is safe to hand to a PacketTransport.
 * It is deliberately separate from {@link Frame} so future transport code does not depend
 * on wire encoding details. Flags are currently always zero and therefore not exposed.
 */
public record PacketEnvelope(
        FrameType frameType,
        StreamType streamType,
        int priority,
        long sequence,
        long dependency,
        int packetId,
        byte[] payload
) {
    public PacketEnvelope {
        Objects.requireNonNull(frameType, "frameType");
        Objects.requireNonNull(streamType, "streamType");
        Objects.requireNonNull(payload, "payload");
        if (priority < 0 || priority > Frame.MAX_PRIORITY) {
            throw new IllegalArgumentException("priority must be in 0..3");
        }
        if (sequence < Frame.SEQUENCE_START || sequence > Frame.MAX_UINT32) {
            throw new IllegalArgumentException("sequence must be in 1..0xFFFFFFFF");
        }
        if (dependency < 0 || dependency > Frame.MAX_UINT32) {
            throw new IllegalArgumentException("dependency must be 0 or a uint32");
        }
        if (packetId < 0) {
            throw new IllegalArgumentException("packetId must be non-negative");
        }
        payload = payload.clone();
    }

    public static PacketEnvelope fromFrame(Frame frame) {
        Objects.requireNonNull(frame, "frame");
        return new PacketEnvelope(frame.frameType(), frame.streamType(), frame.priority(), frame.sequence(),
                frame.dependency(), frame.packetId(), frame.payload());
    }

    public Frame toFrame() {
        return new Frame(frameType, 0, streamType, priority, sequence, dependency, packetId, payload);
    }

    @Override
    public byte[] payload() {
        return payload.clone();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof PacketEnvelope that)) return false;
        return priority == that.priority && sequence == that.sequence && dependency == that.dependency
                && packetId == that.packetId && frameType == that.frameType && streamType == that.streamType
                && Arrays.equals(payload, that.payload);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(frameType, streamType, priority, sequence, dependency, packetId);
        return 31 * result + Arrays.hashCode(payload);
    }
}

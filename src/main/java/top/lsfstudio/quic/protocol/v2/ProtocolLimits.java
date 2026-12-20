package top.lsfstudio.quic.protocol.v2;

/**
 * Bounded resources and limits for the frame protocol. The first two values are
 * enforced by the codec; the queue/time limits are carried here so later scheduler
 * code uses the same configuration source. Defaults match the Phase 2 plan's
 * development starting points, not production recommendations.
 */
public record ProtocolLimits(
        int maxFrameSize,
        int maxPacketSize,
        int maxPendingFrames,
        long maxConnectionQueuedBytes,
        long maxStreamQueuedBytes,
        long maxDependencyWaitMs
) {
    public static final ProtocolLimits DEFAULT = new ProtocolLimits(
            1_048_576,
            1_048_576,
            4096,
            16_777_216L,
            4_194_304L,
            250L
    );

    /**
     * Limits used by the Phase 2C Packet-aware pipeline. A Minecraft wire packet is
     * length-prefixed by a 21-bit VarInt, so its maximum encoded length is
     * (1 &lt;&lt; 21) - 1. Packet-aware connections intentionally skip vanilla compression,
     * so the frame layer must accept that complete vanilla range (still bounded!).
     */
    public static final int MAX_VARINT21_PACKET = (1 << 21) - 1;
    public static final ProtocolLimits PACKET_TRANSPORT = new ProtocolLimits(
            MAX_VARINT21_PACKET + FrameCodec.MAX_HEADER_BYTES,
            MAX_VARINT21_PACKET,
            DEFAULT.maxPendingFrames(),
            DEFAULT.maxConnectionQueuedBytes(),
            DEFAULT.maxStreamQueuedBytes(),
            DEFAULT.maxDependencyWaitMs()
    );

    public ProtocolLimits {
        if (maxFrameSize <= FrameCodec.MAX_HEADER_BYTES) {
            throw new IllegalArgumentException("maxFrameSize must be larger than the maximum frame header");
        }
        if (maxPacketSize < 0) {
            throw new IllegalArgumentException("maxPacketSize must be >= 0");
        }
        if (maxPendingFrames <= 0) {
            throw new IllegalArgumentException("maxPendingFrames must be > 0");
        }
        if (maxConnectionQueuedBytes <= 0 || maxStreamQueuedBytes <= 0) {
            throw new IllegalArgumentException("queued byte limits must be > 0");
        }
        if (maxStreamQueuedBytes > maxConnectionQueuedBytes) {
            throw new IllegalArgumentException("maxStreamQueuedBytes cannot exceed maxConnectionQueuedBytes");
        }
        if (maxDependencyWaitMs <= 0) {
            throw new IllegalArgumentException("maxDependencyWaitMs must be > 0");
        }
    }

    /** Smaller limits convenient for unit tests and malformed-input probes. */
    public static ProtocolLimits ofFrameAndPacket(int maxFrameSize, int maxPacketSize) {
        return new ProtocolLimits(maxFrameSize, maxPacketSize, 16, 65_536L, 16_384L, 250L);
    }
}
package top.lsfstudio.quic.stream;

import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Objects;

/**
 * Phase 2D data-plane router. The Packet classifier chooses a StreamType; the router
 * validates the 2D routing rules, allocates that stream's own outbound sequence and
 * builds the Frame v2. Inbound data is validated against the physical stream's explicit
 * StreamInit binding before its sequence may be committed.
 */
public final class LsfStreamRouter {
    private final LsfStreamManager manager;

    public LsfStreamRouter(LsfStreamManager manager) {
        this.manager = Objects.requireNonNull(manager, "manager");
    }

    public LsfStreamManager manager() {
        return manager;
    }

    /**
     * Selects the logical stream for an outbound frame kind. StreamInit is consumed by
     * LsfStreamManager during initialization and is never routed as data. PING/PONG/GO_AWAY
     * are restricted to S0 CONTROL in Phase 2D. All five values are legal for MINECRAFT_PACKET
     * (classifier-selected; null/default goes to CONTROL).
     */
    public StreamType route(FrameType frameType, StreamType classifierSelection) {
        Objects.requireNonNull(frameType, "frameType");
        return switch (frameType) {
            case MINECRAFT_PACKET -> classifierSelection == null ? StreamType.CONTROL : classifierSelection;
            case PING, PONG, GO_AWAY -> throw new IllegalArgumentException(frameType + " is reserved but not implemented in the Phase 2D data path");
            case HANDSHAKE -> throw new IllegalArgumentException("StreamInit HANDSHAKE is owned by LsfStreamManager, not data routing");
        };
    }

    /** Builds a MINECRAFT_PACKET Frame using the selected stream's independent sequence. */
    public Frame newOutboundPacketFrame(StreamType classifierSelection, int packetId, byte[] encodedPacket) {
        Objects.requireNonNull(encodedPacket, "encodedPacket");
        if (packetId < 0) {
            throw new IllegalArgumentException("packetId must be non-negative, got " + packetId);
        }
        if (!manager.isReady()) {
            throw new IllegalStateException("Stream manager is not READY (" + manager.state() + ")");
        }
        StreamType target = route(FrameType.MINECRAFT_PACKET, classifierSelection);
        LsfStreamContext context = manager.context(target);
        if (!context.isOpen()) {
            throw new IllegalStateException("Stream " + target + " is " + context.state());
        }
        long sequence = context.allocateOutboundSequence();
        context.recordOutboundDataFrame(encodedPacket.length);
        return new Frame(FrameType.MINECRAFT_PACKET, 0, target, target.defaultPriority(),
                sequence, Frame.DEPENDENCY_NONE, packetId, encodedPacket);
    }

    /**
     * Validates an inbound Frame against the physical stream's explicit StreamInit binding.
     * Does not commit the sequence; the caller must call LsfStreamContext.acceptInboundSequence
     * only after any payload-level validation (packetId vs payload etc.) succeeds.
     */
    public LsfStreamContext validateInboundData(StreamType boundStreamType, Frame frame) {
        Objects.requireNonNull(boundStreamType, "boundStreamType");
        Objects.requireNonNull(frame, "frame");
        if (!manager.isReady()) {
            throw new IllegalStateException("Stream manager is not READY (" + manager.state() + ")");
        }
        LsfStreamContext context = manager.context(boundStreamType);
        if (!context.isOpen()) {
            throw new IllegalStateException("Bound stream " + boundStreamType + " is " + context.state());
        }
        if (frame.streamType() != boundStreamType) {
            throw new IllegalArgumentException("Frame streamType " + frame.streamType()
                    + " does not match bound stream " + boundStreamType);
        }
        if (frame.priority() != boundStreamType.defaultPriority()) {
            throw new IllegalArgumentException("Frame priority " + frame.priority() + " for " + boundStreamType
                    + " must be " + boundStreamType.defaultPriority());
        }
        if (frame.dependency() != Frame.DEPENDENCY_NONE) {
            throw new IllegalArgumentException("Phase 2D does not support frame dependencies");
        }
        switch (frame.frameType()) {
            case MINECRAFT_PACKET -> { }
            case PING, PONG, GO_AWAY -> throw new IllegalArgumentException(frame.frameType()
                    + " is reserved but not implemented in the Phase 2D data path");
            case HANDSHAKE -> throw new IllegalArgumentException("Duplicate StreamInit/HANDSHAKE after initialization");
        }
        return context;
    }
}
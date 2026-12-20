package top.lsfstudio.quic.stream;

import top.lsfstudio.quic.ordering.LsfFrameRef;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Phase 2D data-plane router. The Packet classifier chooses a StreamType; the router
 * validates the 2D routing rules, allocates that stream's own outbound sequence and
 * builds the Frame v2. Inbound data is validated against the physical stream's explicit
 * StreamInit binding before its sequence may be committed.
 */
public final class LsfStreamRouter {
    private final LsfStreamManager manager;
    /** Latest outbound hot-stream (CONTROL/REALTIME/INTERACTION) frame, updated on the sending side only. */
    private final AtomicReference<LsfFrameRef> lastHotOutboundFrame = new AtomicReference<>();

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
        // Phase 3.7 hot-stream causal chain: the previous allocated frame among the three
        // latency-sensitive streams (CONTROL=S0, REALTIME=S1, INTERACTION=S2), across a
        // stream boundary, is the single dependency target. This preserves original send
        // order among S0/S1/S2 (including same-tick S0 preconditions before S1/S2) while
        // S3/S4 remain free to overtake. Same-stream targets are skipped because per-stream
        // sequence order already enforces them; the latest sequence still advances the chain.
        // Requires the 29-bit dependency target and fails closed beyond that.
        long dependency = Frame.DEPENDENCY_NONE;
        if (isHotStream(target)) {
            LsfFrameRef current = new LsfFrameRef(target, sequence);
            LsfFrameRef previous = lastHotOutboundFrame.get();
            if (previous != null && previous.streamType() != target) {
                try {
                    dependency = previous.dependencyId();
                } catch (IllegalArgumentException e) {
                    throw new IllegalStateException("Cannot encode hot-stream predecessor " + previous
                            + " as a dependency (29-bit target limit); failing closed", e);
                }
            }
            lastHotOutboundFrame.set(current);
        }
        Frame frame = new Frame(FrameType.MINECRAFT_PACKET, 0, target, target.defaultPriority(),
                sequence, dependency, packetId, encodedPacket);
        return frame;
    }

    /** Hot streams are ordered causally among themselves; S3/S4 are intentionally excluded. */
    private static boolean isHotStream(StreamType type) {
        return type == StreamType.CONTROL || type == StreamType.REALTIME || type == StreamType.INTERACTION;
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
            LsfFrameRef target;
            try {
                target = LsfFrameRef.fromDependency(frame.dependency());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid inbound frame dependency: " + e.getMessage(), e);
            }
            if (target.streamType() == boundStreamType && target.sequence() >= frame.sequence()) {
                throw new IllegalArgumentException("Same-stream dependency " + target
                        + " must precede frame sequence " + frame.sequence());
            }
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
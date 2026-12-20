package top.lsfstudio.quic.stream;

import top.lsfstudio.quic.ordering.LsfFrameRef;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Phase 2D data-plane router. The Packet classifier chooses a StreamType; the router
 * validates the 2D routing rules, allocates that stream's own outbound sequence and
 * builds the Frame v2. Inbound data is validated against the physical stream's explicit
 * StreamInit binding before its sequence may be committed.
 */
public final class LsfStreamRouter {
    private final LsfStreamManager manager;
    /** Latest outbound S1 (REALTIME) sequence this connection allocated, updated on the sending side only. */
    private final AtomicLong lastOutboundRealtimeSequence = new AtomicLong(0L);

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
        // Phase 3.7 semantic dependency pilot: an outbound S2 (INTERACTION) frame records the
        // latest previously-sent S1 (REALTIME) sequence as its single dependency. This makes
        // the receiver wait for that position snapshot before executing the interaction.
        // It does not cover same-tick S0 preconditions; see docs/research/phase3-packet-semantics.md.
        long dependency = Frame.DEPENDENCY_NONE;
        if (target == StreamType.INTERACTION) {
            long targetSequence = lastOutboundRealtimeSequence.get();
            if (targetSequence != 0L) {
                try {
                    dependency = LsfFrameRef.encodeDependency(StreamType.REALTIME, targetSequence);
                } catch (IllegalArgumentException e) {
                    throw new IllegalStateException("Cannot encode latest S1 sequence " + targetSequence
                            + " as a dependency (29-bit target limit); failing closed", e);
                }
            }
        }
        Frame frame = new Frame(FrameType.MINECRAFT_PACKET, 0, target, target.defaultPriority(),
                sequence, dependency, packetId, encodedPacket);
        if (target == StreamType.REALTIME) {
            lastOutboundRealtimeSequence.set(sequence);
        }
        return frame;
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
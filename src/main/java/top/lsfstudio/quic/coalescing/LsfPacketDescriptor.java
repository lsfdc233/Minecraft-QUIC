package top.lsfstudio.quic.coalescing;

import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfPacketClassifier.Direction;
import top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState;

import java.util.Objects;

/**
 * Metadata for one not-yet-sequenced local packet. slotKey identifies the subject whose state
 * is replaced (for example a player or an entity id); it must never be derived from a packet
 * class-name heuristic alone. The class/direction/state triple is the registry key.
 */
public record LsfPacketDescriptor(
        StreamType streamType,
        Class<?> packetClass,
        Direction direction,
        ProtocolState state,
        String slotKey
) {
    public LsfPacketDescriptor {
        Objects.requireNonNull(streamType, "streamType");
        Objects.requireNonNull(packetClass, "packetClass");
        Objects.requireNonNull(direction, "direction");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(slotKey, "slotKey");
        if (slotKey.isBlank()) {
            throw new IllegalArgumentException("slotKey must not be blank");
        }
    }
}

package top.lsfstudio.quic.coalescing;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfPacketClassifier.Direction;
import top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfCoalescingPolicyTest {
    private static final class PositionSnapshot {
    }

    private static final class RotationSnapshot {
    }

    private static final class EntitySnapshotA {
    }

    private static final class EntitySnapshotB {
    }

    private static final class LooksLikeMovePlayerPositionPacket {
    }

    private static final class AttackPacket {
    }

    private static LsfPacketSemanticRegistry registry() {
        LsfPacketSemanticRegistry registry = new LsfPacketSemanticRegistry();
        registry.register(PositionSnapshot.class, Direction.SERVERBOUND, ProtocolState.PLAY,
                LsfPacketSemantics.PLAYER_POSITION_SNAPSHOT);
        registry.register(RotationSnapshot.class, Direction.SERVERBOUND, ProtocolState.PLAY,
                LsfPacketSemantics.PLAYER_ROTATION_SNAPSHOT);
        registry.register(EntitySnapshotA.class, Direction.CLIENTBOUND, ProtocolState.PLAY,
                LsfPacketSemantics.ENTITY_POSITION_SNAPSHOT);
        registry.register(EntitySnapshotB.class, Direction.CLIENTBOUND, ProtocolState.PLAY,
                LsfPacketSemantics.ENTITY_POSITION_SNAPSHOT);
        return registry;
    }

    private static LsfPacketDescriptor descriptor(StreamType stream, Class<?> packetClass, Direction direction,
                                                 ProtocolState state, String slot) {
        return new LsfPacketDescriptor(stream, packetClass, direction, state, slot);
    }

    @Test
    void coalescesOnlyWhenStreamClassDirectionStateSlotAndRegisteredSemanticsAllMatch() {
        LsfCoalescingPolicy policy = new LsfCoalescingPolicy(registry());
        LsfPacketDescriptor base = descriptor(StreamType.REALTIME, PositionSnapshot.class,
                Direction.SERVERBOUND, ProtocolState.PLAY, "player");
        assertTrue(policy.isCoalescable(base));
        assertTrue(policy.canCoalesce(base, base));
        assertTrue(policy.canCoalesce(base, descriptor(StreamType.REALTIME, PositionSnapshot.class,
                Direction.SERVERBOUND, ProtocolState.PLAY, "player")));
        assertFalse(policy.canCoalesce(base, descriptor(StreamType.BULK, PositionSnapshot.class,
                Direction.SERVERBOUND, ProtocolState.PLAY, "player")), "cross-stream replacement forbidden");
        assertFalse(policy.canCoalesce(base, descriptor(StreamType.REALTIME, PositionSnapshot.class,
                Direction.CLIENTBOUND, ProtocolState.PLAY, "player")), "direction mismatch");
        assertFalse(policy.canCoalesce(base, descriptor(StreamType.REALTIME, PositionSnapshot.class,
                Direction.SERVERBOUND, ProtocolState.CONFIGURATION, "player")), "state mismatch");
        assertFalse(policy.canCoalesce(base, descriptor(StreamType.REALTIME, PositionSnapshot.class,
                Direction.SERVERBOUND, ProtocolState.PLAY, "other-player")), "slot/subject mismatch");
        assertFalse(policy.canCoalesce(base, descriptor(StreamType.REALTIME, RotationSnapshot.class,
                Direction.SERVERBOUND, ProtocolState.PLAY, "player")), "different packet/semantic");
        assertFalse(policy.canCoalesce(base, descriptor(StreamType.REALTIME, LooksLikeMovePlayerPositionPacket.class,
                Direction.SERVERBOUND, ProtocolState.PLAY, "player")), "name heuristic is not a whitelist");
        assertFalse(policy.canCoalesce(base, descriptor(StreamType.REALTIME, AttackPacket.class,
                Direction.SERVERBOUND, ProtocolState.PLAY, "player")), "attack must never coalesce");
        assertFalse(policy.canCoalesce(null, base));
        assertFalse(policy.canCoalesce(base, null));
        assertFalse(policy.isCoalescable(descriptor(StreamType.REALTIME, AttackPacket.class,
                Direction.SERVERBOUND, ProtocolState.PLAY, "player")));
    }

    @Test
    void sameSemanticButDifferentExactPacketClassCannotReplaceEachOther() {
        LsfCoalescingPolicy policy = new LsfCoalescingPolicy(registry());
        LsfPacketDescriptor a = descriptor(StreamType.ENTITY, EntitySnapshotA.class,
                Direction.CLIENTBOUND, ProtocolState.PLAY, "entity:42");
        LsfPacketDescriptor b = descriptor(StreamType.ENTITY, EntitySnapshotB.class,
                Direction.CLIENTBOUND, ProtocolState.PLAY, "entity:42");
        assertTrue(policy.isCoalescable(a));
        assertTrue(policy.isCoalescable(b));
        assertFalse(policy.canCoalesce(a, b), "same semantic category does not make different wire classes interchangeable");
        assertFalse(policy.canCoalesce(b, a));
    }
}

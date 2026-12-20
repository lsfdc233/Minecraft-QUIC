package top.lsfstudio.quic.coalescing;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfPacketClassifier.Direction;
import top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfPacketSemanticRegistryTest {
    private static class PositionSnapshot {
    }

    private static final class PositionSnapshotChild extends PositionSnapshot {
    }

    private static final class LooksLikeMovePlayerPositionPacket {
    }

    @Test
    void whitelistIsDenyByDefaultAndKeyedByExactClassDirectionAndState() {
        LsfPacketSemanticRegistry registry = new LsfPacketSemanticRegistry();
        assertEquals(0, registry.size());
        assertTrue(registry.lookup(PositionSnapshot.class, Direction.SERVERBOUND, ProtocolState.PLAY).isEmpty());
        assertFalse(registry.isCoalescable(PositionSnapshot.class, Direction.SERVERBOUND, ProtocolState.PLAY));
        assertTrue(registry.lookup(LooksLikeMovePlayerPositionPacket.class, Direction.SERVERBOUND, ProtocolState.PLAY).isEmpty(),
                "a class name containing Move/Position must not imply coalescability");

        registry.register(PositionSnapshot.class, Direction.SERVERBOUND, ProtocolState.PLAY,
                LsfPacketSemantics.PLAYER_POSITION_SNAPSHOT);
        assertEquals(1, registry.size());
        assertEquals(Optional.of(LsfPacketSemantics.PLAYER_POSITION_SNAPSHOT),
                registry.lookup(PositionSnapshot.class, Direction.SERVERBOUND, ProtocolState.PLAY));
        assertTrue(registry.lookup(PositionSnapshotChild.class, Direction.SERVERBOUND, ProtocolState.PLAY).isEmpty(),
                "subclass identity must not inherit a whitelist entry");
        assertTrue(registry.lookup(PositionSnapshot.class, Direction.CLIENTBOUND, ProtocolState.PLAY).isEmpty());
        assertTrue(registry.lookup(PositionSnapshot.class, Direction.SERVERBOUND, ProtocolState.CONFIGURATION).isEmpty());
        LsfPacketDescriptor descriptor = new LsfPacketDescriptor(StreamType.REALTIME, PositionSnapshot.class,
                Direction.SERVERBOUND, ProtocolState.PLAY, "player");
        assertEquals(Optional.of(LsfPacketSemantics.PLAYER_POSITION_SNAPSHOT), registry.lookup(descriptor));
        assertTrue(registry.lookup(LooksLikeMovePlayerPositionPacket.class, Direction.SERVERBOUND, ProtocolState.PLAY).isEmpty());
    }

    @Test
    void registrationRejectsDuplicatesNullsAndMissingSemantics() {
        LsfPacketSemanticRegistry registry = new LsfPacketSemanticRegistry();
        registry.register(PositionSnapshot.class, Direction.SERVERBOUND, ProtocolState.PLAY,
                LsfPacketSemantics.PLAYER_POSITION_SNAPSHOT);
        assertThrows(IllegalArgumentException.class, () -> registry.register(PositionSnapshot.class,
                Direction.SERVERBOUND, ProtocolState.PLAY, LsfPacketSemantics.PLAYER_ROTATION_SNAPSHOT));
        assertEquals(1, registry.size());
        assertThrows(NullPointerException.class, () -> registry.register(null, Direction.SERVERBOUND,
                ProtocolState.PLAY, LsfPacketSemantics.PLAYER_POSITION_SNAPSHOT));
        assertThrows(NullPointerException.class, () -> registry.register(PositionSnapshot.class, null,
                ProtocolState.PLAY, LsfPacketSemantics.PLAYER_POSITION_SNAPSHOT));
        assertThrows(NullPointerException.class, () -> registry.register(PositionSnapshot.class,
                Direction.SERVERBOUND, null, LsfPacketSemantics.PLAYER_POSITION_SNAPSHOT));
        assertThrows(NullPointerException.class, () -> registry.register(PositionSnapshot.class,
                Direction.SERVERBOUND, ProtocolState.PLAY, null));
        assertThrows(NullPointerException.class, () -> registry.lookup((LsfPacketDescriptor) null));
    }
}
package top.lsfstudio.quic.coalescing;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.stream.LsfPacketClassifier.Direction;
import top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfCoalescingRuntimeTest {
    private static final class ExactRotationCandidate {
    }

    private static final class PosLikeCandidate {
    }

    @Test
    void registryShapeRegistersOnlyTheExactRotationClassForClientboundPlay() {
        LsfPacketSemanticRegistry registry = LsfCoalescingRuntime.buildRegistry(ExactRotationCandidate.class);
        assertEquals(1, registry.size());
        assertEquals(java.util.Optional.of(LsfPacketSemantics.ENTITY_ROTATION_SNAPSHOT),
                registry.lookup(ExactRotationCandidate.class, Direction.CLIENTBOUND, ProtocolState.PLAY));
        assertTrue(registry.lookup(ExactRotationCandidate.class, Direction.SERVERBOUND, ProtocolState.PLAY).isEmpty());
        assertTrue(registry.lookup(ExactRotationCandidate.class, Direction.CLIENTBOUND, ProtocolState.CONFIGURATION).isEmpty());
        assertTrue(registry.lookup(PosLikeCandidate.class, Direction.CLIENTBOUND, ProtocolState.PLAY).isEmpty(),
                "a subclass or different class must never inherit the registration");
    }

    @Test
    void productionBinaryNameIsTheExactRotClass() {
        assertEquals("net.minecraft.network.protocol.game.ClientboundMoveEntityPacket$Rot",
                LsfCoalescingRuntime.ROTATION_CLASS_NAME);
    }
}

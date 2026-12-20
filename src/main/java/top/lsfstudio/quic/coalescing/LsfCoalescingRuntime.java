package top.lsfstudio.quic.coalescing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.lsfstudio.quic.stream.LsfPacketClassifier.Direction;
import top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState;

/**
 * Production semantic whitelist for Phase 3.7 pre-sequence coalescing.
 *
 * <p>The ONLY registration is exact {@code ClientboundMoveEntityPacket.Rot} in CLIENTBOUND PLAY.
 * Its two angle bytes are absolute and its client handler only updates interpolation targets and
 * onGround; losing an intermediate rotation target leaves the final orientation equal to the last
 * packet. {@code Pos/PosRot} are relative-delta chains and must never be registered. The slotKey
 * carries entityId and onGround, so rotations of different entities/ground states never merge.</p>
 *
 * <p>The Minecraft class is loaded by exact binary name so the pure relay/unit-test classpath
 * (which intentionally has no Minecraft classes) can still construct the handler; in that
 * environment the registry is empty and coalescing is denied. In the real game/server classpath
 * the exact class is loaded and registered with ENTITY_ROTATION_SNAPSHOT.</p>
 */
public final class LsfCoalescingRuntime {
    static final String ROTATION_CLASS_NAME =
            "net.minecraft.network.protocol.game.ClientboundMoveEntityPacket$Rot";
    private static final Logger LOGGER = LoggerFactory.getLogger("lsf_quic");
    private static final LsfPacketSemanticRegistry REGISTRY = loadRegistry();

    private LsfCoalescingRuntime() {
    }

    private static LsfPacketSemanticRegistry loadRegistry() {
        try {
            Class<?> rotationClass = Class.forName(ROTATION_CLASS_NAME, false,
                    LsfCoalescingRuntime.class.getClassLoader());
            LsfPacketSemanticRegistry registry = buildRegistry(rotationClass);
            LOGGER.info("LSF QUIC coalescing registry: 1 production registration ({}, CLIENTBOUND PLAY -> ENTITY_ROTATION_SNAPSHOT)",
                    ROTATION_CLASS_NAME);
            return registry;
        } catch (ClassNotFoundException | LinkageError unavailable) {
            LOGGER.warn("LSF QUIC coalescing registry: exact rotation class unavailable on this classpath ({}); coalescing disabled",
                    unavailable.toString());
            return new LsfPacketSemanticRegistry();
        }
    }

    /** Builds the production whitelist shape for an exact rotation class (also testable with a dummy). */
    static LsfPacketSemanticRegistry buildRegistry(Class<?> rotationClass) {
        LsfPacketSemanticRegistry registry = new LsfPacketSemanticRegistry();
        registry.register(rotationClass, Direction.CLIENTBOUND, ProtocolState.PLAY,
                LsfPacketSemantics.ENTITY_ROTATION_SNAPSHOT);
        return registry;
    }

    public static LsfPacketSemanticRegistry registry() {
        return REGISTRY;
    }

    /** A fresh policy over the shared production whitelist. */
    public static LsfCoalescingPolicy newPolicy() {
        return new LsfCoalescingPolicy(REGISTRY);
    }
}

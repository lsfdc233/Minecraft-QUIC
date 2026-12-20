package top.lsfstudio.quic.stream;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Phase 2D conservative Packet classifier: protocol state + direction + actual Packet class.
 * No packet-size heuristics and no global Packet-ID table: the same numeric ID means
 * different packets in different states/directions. Anything not in the small allowlist
 * (KeepAlive, custom payloads, unknown/modded classes, all Login/Configuration packets)
 * stays on S0 CONTROL. See .research/packet-taxonomy.md for ID/source evidence.
 *
 * <p>This class is intentionally free of Minecraft imports so unit tests run without the
 * game classpath. The PacketEncoder mixin maps ProtocolInfo.id()/flow() to these enums
 * and passes packet.getClass().</p>
 */
public final class LsfPacketClassifier {
    public enum ProtocolState { HANDSHAKING, PLAY, STATUS, LOGIN, CONFIGURATION }
    public enum Direction { SERVERBOUND, CLIENTBOUND }

    private static final String GAME = "net.minecraft.network.protocol.game.";

    private static final Map<String, StreamType> SERVERBOUND_PLAY = buildServerbound();
    private static final Map<String, StreamType> CLIENTBOUND_PLAY = buildClientbound();

    private LsfPacketClassifier() {
    }

    public static StreamType classify(ProtocolState state, Direction direction, Class<?> packetClass) {
        Objects.requireNonNull(packetClass, "packetClass");
        return classify(state, direction, packetClass.getName());
    }

    /**
     * Pure classifier. {@code className} is the actual runtime Packet class
     * (for example net.minecraft.network.protocol.game.ServerboundInteractPacket).
     * Anything not allowlisted for this exact state+direction returns CONTROL.
     */
    public static StreamType classify(ProtocolState state, Direction direction, String className) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(direction, "direction");
        Objects.requireNonNull(className, "className");
        if (state != ProtocolState.PLAY) {
            return StreamType.CONTROL;
        }
        return (direction == Direction.SERVERBOUND ? SERVERBOUND_PLAY : CLIENTBOUND_PLAY)
                .getOrDefault(className, StreamType.CONTROL);
    }

    private static Map<String, StreamType> buildServerbound() {
        Map<String, StreamType> map = new HashMap<>();
        add(map, StreamType.REALTIME,
                GAME + "ServerboundMovePlayerPacket$Pos",
                GAME + "ServerboundMovePlayerPacket$PosRot",
                GAME + "ServerboundMovePlayerPacket$Rot",
                GAME + "ServerboundMovePlayerPacket$StatusOnly",
                GAME + "ServerboundPlayerInputPacket",
                GAME + "ServerboundAcceptTeleportationPacket");
        add(map, StreamType.INTERACTION,
                GAME + "ServerboundInteractPacket",
                GAME + "ServerboundSwingPacket",
                GAME + "ServerboundUseItemPacket",
                GAME + "ServerboundUseItemOnPacket",
                GAME + "ServerboundPlayerActionPacket");
        add(map, StreamType.BULK, GAME + "ServerboundChunkBatchReceivedPacket");
        return Map.copyOf(map);
    }

    private static Map<String, StreamType> buildClientbound() {
        Map<String, StreamType> map = new HashMap<>();
        add(map, StreamType.REALTIME, GAME + "ClientboundPlayerPositionPacket");
        add(map, StreamType.ENTITY,
                GAME + "ClientboundAddEntityPacket",
                GAME + "ClientboundAddExperienceOrbPacket",
                GAME + "ClientboundAnimatePacket",
                GAME + "ClientboundDamageEventPacket",
                GAME + "ClientboundEntityEventPacket",
                GAME + "ClientboundHurtAnimationPacket",
                GAME + "ClientboundMoveEntityPacket$Pos",
                GAME + "ClientboundMoveEntityPacket$PosRot",
                GAME + "ClientboundMoveEntityPacket$Rot",
                GAME + "ClientboundRemoveEntitiesPacket",
                GAME + "ClientboundRemoveMobEffectPacket",
                GAME + "ClientboundRotateHeadPacket",
                GAME + "ClientboundSetEntityDataPacket",
                GAME + "ClientboundSetEntityLinkPacket",
                GAME + "ClientboundSetEntityMotionPacket",
                GAME + "ClientboundSetEquipmentPacket",
                GAME + "ClientboundSetPassengersPacket",
                GAME + "ClientboundTeleportEntityPacket",
                GAME + "ClientboundUpdateAttributesPacket",
                GAME + "ClientboundUpdateMobEffectPacket");
        add(map, StreamType.BULK,
                GAME + "ClientboundLevelChunkWithLightPacket",
                GAME + "ClientboundLightUpdatePacket",
                GAME + "ClientboundChunksBiomesPacket",
                GAME + "ClientboundForgetLevelChunkPacket",
                GAME + "ClientboundChunkBatchStartPacket",
                GAME + "ClientboundChunkBatchFinishedPacket");
        return Map.copyOf(map);
    }

    private static void add(Map<String, StreamType> map, StreamType type, String... classNames) {
        for (String className : classNames) {
            StreamType previous = map.put(className, type);
            if (previous != null) {
                throw new IllegalStateException("Duplicate classifier rule for " + className);
            }
        }
    }
}

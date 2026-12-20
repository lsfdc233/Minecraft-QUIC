package top.lsfstudio.quic.stream;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static top.lsfstudio.quic.stream.LsfPacketClassifier.Direction.CLIENTBOUND;
import static top.lsfstudio.quic.stream.LsfPacketClassifier.Direction.SERVERBOUND;
import static top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState.CONFIGURATION;
import static top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState.HANDSHAKING;
import static top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState.LOGIN;
import static top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState.PLAY;
import static top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState.STATUS;

class LsfPacketClassifierTest {
    private static final String GAME = "net.minecraft.network.protocol.game.";
    private static final String COMMON = "net.minecraft.network.protocol.common.";

    private static String game(String simpleName) {
        return GAME + simpleName;
    }

    @Test
    void allNonPlayStatesAlwaysStayOnControl() {
        List<String> classes = List.of(game("ServerboundMovePlayerPacket$Pos"), game("ServerboundInteractPacket"),
                game("ServerboundUseItemPacket"), game("ClientboundLevelChunkWithLightPacket"),
                game("ClientboundAddEntityPacket"), game("ClientboundPlayerPositionPacket"));
        for (LsfPacketClassifier.ProtocolState state : List.of(HANDSHAKING, STATUS, LOGIN, CONFIGURATION)) {
            for (String clazz : classes) {
                for (LsfPacketClassifier.Direction flow : LsfPacketClassifier.Direction.values()) {
                    assertEquals(StreamType.CONTROL, LsfPacketClassifier.classify(state, flow, clazz),
                            state + "/" + flow + "/" + clazz);
                }
            }
        }
    }

    @Test
    void playServerboundRealtimePacketsGoToS1() {
        for (String clazz : List.of(
                game("ServerboundMovePlayerPacket$Pos"),
                game("ServerboundMovePlayerPacket$PosRot"),
                game("ServerboundMovePlayerPacket$Rot"),
                game("ServerboundMovePlayerPacket$StatusOnly"),
                game("ServerboundPlayerInputPacket"),
                game("ServerboundAcceptTeleportationPacket"))) {
            assertEquals(StreamType.REALTIME, LsfPacketClassifier.classify(PLAY, SERVERBOUND, clazz), clazz);
        }
    }

    @Test
    void playServerboundActionsGoToInteractionS2() {
        for (String clazz : List.of(
                game("ServerboundInteractPacket"),
                game("ServerboundSwingPacket"),
                game("ServerboundUseItemPacket"),
                game("ServerboundUseItemOnPacket"),
                game("ServerboundPlayerActionPacket"))) {
            assertEquals(StreamType.INTERACTION, LsfPacketClassifier.classify(PLAY, SERVERBOUND, clazz), clazz);
        }
    }

    @Test
    void playClientboundRealtimeTeleportGoesToS1() {
        assertEquals(StreamType.REALTIME,
                LsfPacketClassifier.classify(PLAY, CLIENTBOUND, game("ClientboundPlayerPositionPacket")));
    }

    @Test
    void playClientboundEntityPacketsGoToS3() {
        for (String clazz : List.of(
                game("ClientboundAddEntityPacket"),
                game("ClientboundAddExperienceOrbPacket"),
                game("ClientboundAnimatePacket"),
                game("ClientboundDamageEventPacket"),
                game("ClientboundEntityEventPacket"),
                game("ClientboundHurtAnimationPacket"),
                game("ClientboundMoveEntityPacket$Pos"),
                game("ClientboundMoveEntityPacket$PosRot"),
                game("ClientboundMoveEntityPacket$Rot"),
                game("ClientboundRemoveEntitiesPacket"),
                game("ClientboundRemoveMobEffectPacket"),
                game("ClientboundRotateHeadPacket"),
                game("ClientboundSetEntityDataPacket"),
                game("ClientboundSetEntityLinkPacket"),
                game("ClientboundSetEntityMotionPacket"),
                game("ClientboundSetEquipmentPacket"),
                game("ClientboundSetPassengersPacket"),
                game("ClientboundTeleportEntityPacket"),
                game("ClientboundUpdateAttributesPacket"),
                game("ClientboundUpdateMobEffectPacket"))) {
            assertEquals(StreamType.ENTITY, LsfPacketClassifier.classify(PLAY, CLIENTBOUND, clazz), clazz);
        }
    }

    @Test
    void playChunkAndLightPacketsGoToBulkS4() {
        for (String clazz : List.of(
                game("ClientboundLevelChunkWithLightPacket"),
                game("ClientboundLightUpdatePacket"),
                game("ClientboundChunksBiomesPacket"),
                game("ClientboundForgetLevelChunkPacket"),
                game("ClientboundChunkBatchStartPacket"),
                game("ClientboundChunkBatchFinishedPacket"))) {
            assertEquals(StreamType.BULK, LsfPacketClassifier.classify(PLAY, CLIENTBOUND, clazz), clazz);
        }
        assertEquals(StreamType.BULK, LsfPacketClassifier.classify(PLAY, SERVERBOUND, game("ServerboundChunkBatchReceivedPacket")));
    }

    @Test
    void keepAliveCustomPayloadAndUnlistedPacketsStayOnControl() {
        List<String> control = List.of(
                COMMON + "ServerboundKeepAlivePacket",
                COMMON + "ClientboundKeepAlivePacket",
                COMMON + "ServerboundCustomPayloadPacket",
                COMMON + "ClientboundCustomPayloadPacket",
                game("ServerboundChatPacket"),
                game("ServerboundContainerClickPacket"),
                game("ServerboundMoveVehiclePacket"),
                game("ClientboundBlockUpdatePacket"),
                game("ClientboundRespawnPacket"),
                game("ClientboundLoginPacket"),
                game("ClientboundMoveVehiclePacket"),
                game("ClientboundSetHealthPacket"));
        for (String clazz : control) {
            LsfPacketClassifier.Direction flow = clazz.contains(".Serverbound") ? SERVERBOUND : CLIENTBOUND;
            assertEquals(StreamType.CONTROL, LsfPacketClassifier.classify(PLAY, flow, clazz), clazz);
        }
    }

    @Test
    void directionIsPartOfTheKeyAndWrongDirectionFallsBackToControl() {
        assertEquals(StreamType.CONTROL, LsfPacketClassifier.classify(PLAY, CLIENTBOUND, game("ServerboundInteractPacket")));
        assertEquals(StreamType.CONTROL, LsfPacketClassifier.classify(PLAY, SERVERBOUND, game("ClientboundLevelChunkWithLightPacket")));
        assertEquals(StreamType.CONTROL, LsfPacketClassifier.classify(PLAY, SERVERBOUND, game("ClientboundAddEntityPacket")));
        assertEquals(StreamType.CONTROL, LsfPacketClassifier.classify(PLAY, CLIENTBOUND, game("ServerboundMovePlayerPacket$Pos")));
    }

    @Test
    void unknownModdedAndNullInputsAreHandled() {
        assertEquals(StreamType.CONTROL, LsfPacketClassifier.classify(PLAY, CLIENTBOUND, "com.example.mod.MyPayloadPacket"));
        assertEquals(StreamType.CONTROL, LsfPacketClassifier.classify(PLAY, SERVERBOUND, "com.example.mod.MyPayloadPacket"));
        assertThrows(NullPointerException.class, () -> LsfPacketClassifier.classify(null, SERVERBOUND, game("ServerboundInteractPacket")));
        assertThrows(NullPointerException.class, () -> LsfPacketClassifier.classify(PLAY, null, game("ServerboundInteractPacket")));
        assertThrows(NullPointerException.class, () -> LsfPacketClassifier.classify(PLAY, SERVERBOUND, (String) null));
        assertThrows(NullPointerException.class, () -> LsfPacketClassifier.classify(PLAY, SERVERBOUND, (Class<?>) null));
    }
}

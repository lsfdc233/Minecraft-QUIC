package top.lsfstudio.quic.stream;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamInit;
import top.lsfstudio.quic.protocol.v2.StreamType;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LsfStreamRouterTest {
    private static final byte[] NONCE = new byte[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};

    private static LsfStreamManager readyClient() {
        LsfStreamManager manager = new LsfStreamManager(LsfStreamManager.Role.CLIENT, NONCE, ProtocolLimits.PACKET_TRANSPORT);
        for (StreamType type : StreamType.values()) {
            manager.beginClientStream(type);
            manager.acceptServerResponse(type, StreamInit.accept(type, NONCE).toFrame(1L));
        }
        return manager;
    }

    @Test
    void routeRulesUseClassifierSelectionOnlyForMinecraftPackets() {
        LsfStreamRouter router = new LsfStreamRouter(readyClient());
        assertEquals(StreamType.BULK, router.route(FrameType.MINECRAFT_PACKET, StreamType.BULK));
        assertEquals(StreamType.CONTROL, router.route(FrameType.MINECRAFT_PACKET, null));
        for (FrameType reserved : new FrameType[]{FrameType.PING, FrameType.PONG, FrameType.GO_AWAY}) {
            assertThrows(IllegalArgumentException.class, () -> router.route(reserved, StreamType.BULK));
        }
        assertThrows(IllegalArgumentException.class, () -> router.route(FrameType.HANDSHAKE, StreamType.CONTROL));
        assertThrows(NullPointerException.class, () -> router.route(null, StreamType.CONTROL));
    }

    @Test
    void buildsFramesWithStreamLocalSequencesAndFixedPriority() {
        LsfStreamManager manager = readyClient();
        LsfStreamRouter router = new LsfStreamRouter(manager);
        byte[] payload = {0x27, 0x01, 0x02};
        Frame firstBulk = router.newOutboundPacketFrame(StreamType.BULK, 0x27, payload);
        assertEquals(FrameType.MINECRAFT_PACKET, firstBulk.frameType());
        assertEquals(StreamType.BULK, firstBulk.streamType());
        assertEquals(StreamType.BULK.defaultPriority(), firstBulk.priority());
        assertEquals(2L, firstBulk.sequence(), "HANDSHAKE already consumed sequence 1");
        assertEquals(Frame.DEPENDENCY_NONE, firstBulk.dependency());
        assertEquals(0x27, firstBulk.packetId());
        assertArrayEquals(payload, firstBulk.payload());
        assertEquals(3L, router.newOutboundPacketFrame(StreamType.BULK, 0x27, payload).sequence());
        assertEquals(2L, router.newOutboundPacketFrame(StreamType.ENTITY, 0x58, payload).sequence(),
                "ENTITY has its own sequence independent of BULK");
        assertEquals(2L, router.newOutboundPacketFrame(StreamType.CONTROL, 0x26, new byte[]{0x26}).sequence());
        assertEquals(StreamType.CONTROL, router.newOutboundPacketFrame(null, 0x00, new byte[]{0x01}).streamType());
        assertEquals(4L, router.newOutboundPacketFrame(StreamType.CONTROL, 0x00, new byte[]{0x01}).sequence());
    }

    @Test
    void outboundRequiresReadyManagerAndNeverBuildsForClosedStream() {
        LsfStreamManager manager = new LsfStreamManager(LsfStreamManager.Role.CLIENT, NONCE, ProtocolLimits.PACKET_TRANSPORT);
        LsfStreamRouter router = new LsfStreamRouter(manager);
        assertThrows(IllegalStateException.class, () -> router.newOutboundPacketFrame(StreamType.CONTROL, 1, new byte[]{1}));
        manager.close();
        LsfStreamManager ready = readyClient();
        LsfStreamRouter readyRouter = new LsfStreamRouter(ready);
        ready.closeStream(StreamType.ENTITY);
        assertThrows(IllegalStateException.class, () -> readyRouter.newOutboundPacketFrame(StreamType.ENTITY, 1, new byte[]{1}));
        assertThrows(IllegalStateException.class, () -> readyRouter.newOutboundPacketFrame(StreamType.CONTROL, 1, new byte[]{1}));
    }

    @Test
    void inboundValidationChecksBindingPriorityDependencyAndFrameKind() {
        LsfStreamRouter router = new LsfStreamRouter(readyClient());
        Frame bulkData = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK, 3, 2L, 0, 0x27, new byte[]{0x27});
        LsfStreamContext context = router.validateInboundData(StreamType.BULK, bulkData);
        assertEquals(StreamType.BULK, context.streamType());
        Frame ping = new Frame(FrameType.PING, 0, StreamType.CONTROL, 0, 2L, 0, 0, new byte[0]);
        // Phase 2D reserves PING/PONG/GO_AWAY but does not implement them in the data path.
        assertThrows(IllegalArgumentException.class, () -> router.validateInboundData(StreamType.CONTROL, ping));
        assertThrows(IllegalArgumentException.class, () -> router.validateInboundData(StreamType.BULK, ping));
        assertThrows(IllegalArgumentException.class, () -> router.validateInboundData(StreamType.ENTITY,
                new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.ENTITY, 0, 2L, 0, 0x58, new byte[]{0x58})));
        assertThrows(IllegalArgumentException.class, () -> router.validateInboundData(StreamType.ENTITY,
                new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK, 3, 2L, 0, 0x58, new byte[]{0x58})));
        assertThrows(IllegalArgumentException.class, () -> router.validateInboundData(StreamType.ENTITY,
                new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.ENTITY, 2, 2L, 7, 0x58, new byte[]{0x58})));
        assertThrows(IllegalArgumentException.class, () -> router.validateInboundData(StreamType.CONTROL,
                StreamInit.accept(StreamType.CONTROL, NONCE).toFrame(1L)));
        assertThrows(IllegalArgumentException.class, () -> router.validateInboundData(StreamType.CONTROL,
                new Frame(FrameType.GO_AWAY, 0, StreamType.REALTIME, 0, 2L, 0, 0, new byte[0])));
        assertThrows(NullPointerException.class, () -> router.validateInboundData(null, bulkData));
        assertThrows(NullPointerException.class, () -> router.validateInboundData(StreamType.BULK, null));
    }

    @Test
    void inboundValidationRequiresReadyManager() {
        LsfStreamManager manager = new LsfStreamManager(LsfStreamManager.Role.CLIENT, NONCE, ProtocolLimits.PACKET_TRANSPORT);
        LsfStreamRouter router = new LsfStreamRouter(manager);
        Frame frame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.CONTROL, 0, 2L, 0, 0, new byte[]{0});
        assertThrows(IllegalStateException.class, () -> router.validateInboundData(StreamType.CONTROL, frame));
        manager.close();
        assertThrows(IllegalStateException.class, () -> router.validateInboundData(StreamType.CONTROL, frame));
    }
}
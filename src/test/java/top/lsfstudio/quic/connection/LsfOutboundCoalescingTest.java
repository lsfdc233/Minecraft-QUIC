package top.lsfstudio.quic.connection;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.coalescing.LsfCoalescingPolicy;
import top.lsfstudio.quic.coalescing.LsfPacketSemanticRegistry;
import top.lsfstudio.quic.coalescing.LsfPacketSemantics;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamInit;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfPacketClassifier.Direction;
import top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState;
import top.lsfstudio.quic.stream.LsfStreamManager;
import top.lsfstudio.quic.stream.LsfStreamRouter;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real Rot pre-sequence coalescing integration over the outbound Frame adapter. */
class LsfOutboundCoalescingTest {
    private static final byte[] NONCE = new byte[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;
    private static final int ARBITRARY_ROT_PACKET_ID = 0x3F;

    /** Minimal exact-class stand-in so this JUnit classpath (no Minecraft classes) can exercise the real handler. */
    private static final class RotationCandidate {
    }

    private static LsfCoalescingPolicy rotationPolicy() {
        LsfPacketSemanticRegistry registry = new LsfPacketSemanticRegistry();
        registry.register(RotationCandidate.class, Direction.CLIENTBOUND, ProtocolState.PLAY,
                LsfPacketSemantics.ENTITY_ROTATION_SNAPSHOT);
        return new LsfCoalescingPolicy(registry);
    }

    private static LsfConnectionContext multiContext() {
        LsfStreamManager manager = new LsfStreamManager(LsfStreamManager.Role.CLIENT, NONCE, LIMITS);
        for (StreamType type : StreamType.values()) {
            manager.beginClientStream(type);
            manager.acceptServerResponse(type, StreamInit.accept(type, NONCE).toFrame(1L));
        }
        LsfConnectionContext context = LsfConnectionContext.negotiatingMultiStream(
                "example.test", 25565, LIMITS, new LsfStreamRouter(manager), manager::close);
        context.markActive();
        return context;
    }

    private static byte[] bytes(ByteBuf buffer) {
        byte[] copy = new byte[buffer.readableBytes()];
        buffer.getBytes(buffer.readerIndex(), copy);
        return copy;
    }

    private static ByteBuf buf(byte[] data) {
        return Unpooled.wrappedBuffer(data);
    }

    private static byte[] rotEncoded(int entityId, int yRot, int xRot, boolean onGround) {
        ByteBuf packet = Unpooled.buffer();
        VarInts.write(packet, ARBITRARY_ROT_PACKET_ID);
        VarInts.write(packet, entityId);
        packet.writeByte(yRot);
        packet.writeByte(xRot);
        packet.writeByte(onGround ? 1 : 0);
        byte[] encoded = bytes(packet);
        packet.release();
        return encoded;
    }

    private static byte[] regularEncoded(int packetId, int... payload) {
        ByteBuf packet = Unpooled.buffer();
        VarInts.write(packet, packetId);
        for (int value : payload) {
            packet.writeByte(value);
        }
        byte[] encoded = bytes(packet);
        packet.release();
        return encoded;
    }

    private static byte[] vanillaFrame(byte[] encodedPacket) {
        ByteBuf framed = Unpooled.buffer();
        VarInts.write(framed, encodedPacket.length);
        framed.writeBytes(encodedPacket);
        byte[] result = bytes(framed);
        framed.release();
        return result;
    }

    private static void recordRotHint(EmbeddedChannel channel) {
        LsfOutboundRouting.recordSelection(channel, false, StreamType.ENTITY);
        LsfOutboundRouting.recordCoalescingCandidate(channel, RotationCandidate.class,
                Direction.CLIENTBOUND, ProtocolState.PLAY);
    }

    private static Frame readFrame(EmbeddedChannel channel) throws Exception {
        ByteBuf wire = channel.readOutbound();
        if (wire == null) {
            return null;
        }
        try {
            return FrameCodec.decode(bytes(wire), LIMITS);
        } finally {
            wire.release();
        }
    }

    @Test
    void twoConsecutiveSameSlotRotSnapshotsCoalesceBeforeSequenceAssignment() throws Exception {
        LsfConnectionContext context = multiContext();
        EmbeddedChannel channel = new EmbeddedChannel(new LsfFrameOutboundHandler(context, rotationPolicy()));
        try {
            byte[] first = rotEncoded(42, 10, 20, false);
            byte[] second = rotEncoded(42, 30, 40, false);
            recordRotHint(channel);
            ChannelPromise p1 = channel.newPromise();
            channel.write(buf(vanillaFrame(first)), p1);
            recordRotHint(channel);
            ChannelPromise p2 = channel.newPromise();
            channel.write(buf(vanillaFrame(second)), p2);
            assertFalse(p1.isDone(), "the first Rot is staged before sequence assignment");
            assertFalse(p2.isDone());
            assertNull(channel.readOutbound(), "no frame may be emitted before the staging flush turn");

            channel.runPendingTasks();
            Frame merged = readFrame(channel);
            assertEquals(StreamType.ENTITY, merged.streamType());
            assertEquals(2L, merged.sequence(), "only ONE sequence was allocated for two merged snapshots");
            assertArrayEquals(second, merged.payload(), "the tail (latest absolute angles) is preserved");
            assertTrue(p1.isSuccess(), "both original write promises complete when the coalesced frame is written");
            assertTrue(p2.isSuccess());
            assertNull(channel.readOutbound());

            // The next (non-candidate) ENTITY frame must use the following sequence, with no gap.
            byte[] next = regularEncoded(0x58, 1, 2, 3);
            LsfOutboundRouting.recordSelection(channel, false, StreamType.ENTITY);
            ChannelPromise p3 = channel.newPromise();
            channel.write(buf(vanillaFrame(next)), p3);
            channel.flush();
            assertTrue(p3.isSuccess());
            Frame following = readFrame(channel);
            assertEquals(3L, following.sequence());
            assertArrayEquals(next, following.payload());
            assertFalse(channel.finish());
        } finally {
            channel.finishAndReleaseAll();
            context.close();
        }
    }

    @Test
    void differentEntityOrGroundSlotNeverCoalescesAndInterveningOperationIsPreserved() throws Exception {
        LsfConnectionContext context = multiContext();
        EmbeddedChannel channel = new EmbeddedChannel(new LsfFrameOutboundHandler(context, rotationPolicy()));
        try {
            byte[] entity42 = rotEncoded(42, 1, 2, false);
            byte[] entity43 = rotEncoded(43, 3, 4, false);
            recordRotHint(channel);
            ChannelPromise p1 = channel.newPromise();
            channel.write(buf(vanillaFrame(entity42)), p1);
            recordRotHint(channel);
            ChannelPromise p2 = channel.newPromise();
            channel.write(buf(vanillaFrame(entity43)), p2);
            channel.runPendingTasks();
            Frame first = readFrame(channel);
            Frame second = readFrame(channel);
            assertEquals(2L, first.sequence());
            assertEquals(3L, second.sequence());
            assertArrayEquals(entity42, first.payload());
            assertArrayEquals(entity43, second.payload(), "different entityId/slot must not merge");
            assertNull(channel.readOutbound());

            // Same entity, same ground, but an intervening non-candidate S3 packet must be preserved
            // in order between two Rot snapshots; the later Rot must not replace across it.
            recordRotHint(channel);
            ChannelPromise p3 = channel.newPromise();
            channel.write(buf(vanillaFrame(rotEncoded(42, 5, 6, false))), p3);
            byte[] intervening = regularEncoded(0x58, 9, 8, 7);
            LsfOutboundRouting.recordSelection(channel, false, StreamType.ENTITY);
            ChannelPromise p4 = channel.newPromise();
            channel.write(buf(vanillaFrame(intervening)), p4);
            recordRotHint(channel);
            ChannelPromise p5 = channel.newPromise();
            channel.write(buf(vanillaFrame(rotEncoded(42, 7, 8, false))), p5);
            channel.runPendingTasks();
            Frame before = readFrame(channel);
            Frame middle = readFrame(channel);
            Frame after = readFrame(channel);
            assertEquals(4L, before.sequence());
            assertEquals(5L, middle.sequence());
            assertArrayEquals(intervening, middle.payload());
            assertEquals(6L, after.sequence());
            assertArrayEquals(rotEncoded(42, 5, 6, false), before.payload(), "first Rot payload unchanged");
            assertTrue(p3.isSuccess() && p4.isSuccess() && p5.isSuccess());
            assertNull(channel.readOutbound());
            assertFalse(channel.finish());
        } finally {
            channel.finishAndReleaseAll();
            context.close();
        }
    }

    @Test
    void differentOnGroundRotSlotsDoNotCoalesce() throws Exception {
        LsfConnectionContext context = multiContext();
        EmbeddedChannel channel = new EmbeddedChannel(new LsfFrameOutboundHandler(context, rotationPolicy()));
        try {
            recordRotHint(channel);
            ChannelPromise p1 = channel.newPromise();
            channel.write(buf(vanillaFrame(rotEncoded(7, 11, 12, false))), p1);
            recordRotHint(channel);
            ChannelPromise p2 = channel.newPromise();
            channel.write(buf(vanillaFrame(rotEncoded(7, 13, 14, true))), p2);
            channel.runPendingTasks();
            Frame first = readFrame(channel);
            Frame second = readFrame(channel);
            assertEquals(2L, first.sequence());
            assertEquals(3L, second.sequence(), "onGround is part of slotKey and prevents coalescing");
            assertEquals(0, first.payload()[first.payload().length - 1]);
            assertEquals(1, second.payload()[second.payload().length - 1]);
            assertNull(channel.readOutbound());
            assertFalse(channel.finish());
        } finally {
            channel.finishAndReleaseAll();
            context.close();
        }
    }
}
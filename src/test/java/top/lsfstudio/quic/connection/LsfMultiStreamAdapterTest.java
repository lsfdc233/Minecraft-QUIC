package top.lsfstudio.quic.connection;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamInit;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfStreamManager;
import top.lsfstudio.quic.stream.LsfStreamRouter;

import java.net.InetSocketAddress;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfMultiStreamAdapterTest {
    private static final byte[] NONCE = new byte[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;

    private static LsfStreamManager readyClientManager() {
        LsfStreamManager manager = new LsfStreamManager(LsfStreamManager.Role.CLIENT, NONCE, LIMITS);
        for (StreamType type : StreamType.values()) {
            manager.beginClientStream(type);
            manager.acceptServerResponse(type, StreamInit.accept(type, NONCE).toFrame(1L));
        }
        return manager;
    }

    private static LsfConnectionContext multiContext() {
        LsfStreamManager manager = readyClientManager();
        LsfStreamRouter router = new LsfStreamRouter(manager);
        LsfConnectionContext context = LsfConnectionContext.negotiatingMultiStream(
                "example.test", 25565, LIMITS, router, manager::close);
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

    private static byte[] encodedPacket(int packetId, byte[] payload) {
        ByteBuf packet = Unpooled.buffer();
        VarInts.write(packet, packetId);
        packet.writeBytes(payload);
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

    @Test
    void serverMultiStreamFactoryExposesItsObservedInitialEndpointReadOnly() {
        InetSocketAddress observed = new InetSocketAddress("203.0.113.9", 54321);
        LsfStreamManager manager = readyClientManager();
        LsfConnectionContext context = LsfConnectionContext.negotiatingMultiStream(
                "play.example.test", 25565, LIMITS, new LsfStreamRouter(manager), null, observed);
        assertSame(observed, context.remoteAddress());
        context.markActive();
        context.close();
        assertSame(observed, context.remoteAddress(), "remote peer stays readable and immutable after close");
        assertNull(multiContext().remoteAddress(), "contexts without a server peer keep the null legacy value");
    }

    @Test
    void outboundAdapterUsesHintPriorityAndPerStreamSequence() throws Exception {
        LsfConnectionContext context = multiContext();
        LsfStreamManager manager = context.streamRouter().manager();
        EmbeddedChannel channel = new EmbeddedChannel(new LsfFrameOutboundHandler(context));
        try {
            byte[] interactionPacket = encodedPacket(0x38, new byte[]{1, 2, 3});
            LsfOutboundRouting.recordSelection(channel, false, StreamType.INTERACTION);
            assertTrue(channel.writeOutbound(buf(vanillaFrame(interactionPacket))));
            ByteBuf wire = channel.readOutbound();
            Frame interaction = FrameCodec.decode(bytes(wire), LIMITS);
            wire.release();
            assertEquals(FrameType.MINECRAFT_PACKET, interaction.frameType());
            assertEquals(StreamType.INTERACTION, interaction.streamType());
            assertEquals(StreamType.INTERACTION.defaultPriority(), interaction.priority());
            assertEquals(2L, interaction.sequence(), "handshake consumed sequence 1 on this stream");
            assertEquals(0x38, interaction.packetId());
            assertArrayEquals(interactionPacket, interaction.payload());

            // No hint -> conservative CONTROL, and CONTROL has its own sequence starting at 2.
            byte[] controlPacket = encodedPacket(0x04, new byte[]{0x04, 7});
            assertTrue(channel.writeOutbound(buf(vanillaFrame(controlPacket))));
            ByteBuf wire2 = channel.readOutbound();
            Frame control = FrameCodec.decode(bytes(wire2), LIMITS);
            wire2.release();
            assertEquals(StreamType.CONTROL, control.streamType());
            assertEquals(0, control.priority());
            assertEquals(2L, control.sequence());

            // BULK has not sent data yet, so it starts at 2 independently; its next frame is 3.
            byte[] bulkPacket = encodedPacket(0x27, new byte[]{0x27, 9});
            LsfOutboundRouting.recordSelection(channel, false, StreamType.BULK);
            assertTrue(channel.writeOutbound(buf(vanillaFrame(bulkPacket))));
            ByteBuf wire3 = channel.readOutbound();
            Frame bulk = FrameCodec.decode(bytes(wire3), LIMITS);
            wire3.release();
            assertEquals(StreamType.BULK, bulk.streamType());
            assertEquals(3, bulk.priority());
            assertEquals(2L, bulk.sequence());
            LsfOutboundRouting.recordSelection(channel, false, StreamType.BULK);
            assertTrue(channel.writeOutbound(buf(vanillaFrame(bulkPacket))));
            ByteBuf wire4 = channel.readOutbound();
            Frame bulk2 = FrameCodec.decode(bytes(wire4), LIMITS);
            wire4.release();
            assertEquals(3L, bulk2.sequence());
            assertEquals(3L, manager.context(StreamType.INTERACTION).allocateOutboundSequence());
            assertEquals(3L, manager.context(StreamType.CONTROL).allocateOutboundSequence());
            assertNull(channel.readOutbound());
            assertFalse(channel.finish());
        } finally {
            channel.finishAndReleaseAll();
            context.close();
        }
    }

    @Test
    void inboundAdapterUsesPerStreamSequencesAndRestoresVanillaPacketBytes() throws Exception {
        LsfConnectionContext context = multiContext();
        LsfStreamManager manager = context.streamRouter().manager();
        EmbeddedChannel channel = new EmbeddedChannel(new LsfFrameInboundHandler(context));
        try {
            byte[] bulkPayload = encodedPacket(0x27, new byte[]{0x27, 1, 2, 3, 4});
            Frame bulk = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK, 3, 2L, 0, 0x27, bulkPayload);
            assertTrue(channel.writeInbound(buf(FrameCodec.encode(bulk, LIMITS))));
            ByteBuf restoredBulk = channel.readInbound();
            assertArrayEquals(vanillaFrame(bulkPayload), bytes(restoredBulk));
            restoredBulk.release();
            assertEquals(3L, manager.context(StreamType.BULK).expectedInboundSequence());

            byte[] entityPayload = encodedPacket(0x58, new byte[]{0x58, 5, 6});
            Frame entity = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.ENTITY, 2, 2L, 0, 0x58, entityPayload);
            assertTrue(channel.writeInbound(buf(FrameCodec.encode(entity, LIMITS))));
            ByteBuf restoredEntity = channel.readInbound();
            assertArrayEquals(vanillaFrame(entityPayload), bytes(restoredEntity));
            restoredEntity.release();
            assertEquals(3L, manager.context(StreamType.ENTITY).expectedInboundSequence());
            assertEquals(3L, manager.context(StreamType.BULK).expectedInboundSequence(), "other streams must be unchanged");

            // BULK seq 3 is accepted next; CONTROL is still waiting for its own seq 2.
            Frame bulk3 = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK, 3, 3L, 0, 0x27, bulkPayload);
            assertTrue(channel.writeInbound(buf(FrameCodec.encode(bulk3, LIMITS))));
            ((ByteBuf) channel.readInbound()).release();
            assertEquals(4L, manager.context(StreamType.BULK).expectedInboundSequence());
            assertEquals(2L, manager.context(StreamType.CONTROL).expectedInboundSequence());
            assertNull(channel.readInbound());
            assertFalse(channel.finish());
        } finally {
            channel.finishAndReleaseAll();
            context.close();
        }
    }

    @Test
    void inboundAdapterRejectsProtocolViolationsWithoutAdvancingAnySequence() {
        byte[] payload = encodedPacket(0x27, new byte[]{0x27, 1});
        Frame wrongPriority = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK, 2, 2L, 0, 0x27, payload);
        assertRejectedWithoutAdvance(wrongPriority, StreamType.BULK);

        Frame wrongSequence = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK, 3, 3L, 0, 0x27, payload);
        assertRejectedWithoutAdvance(wrongSequence, StreamType.BULK);

        // REALTIME requires priority 0, so this is rejected by router priority validation.
        // Physical streamType-vs-binding mismatch is enforced in MultiStreamRelay and tested in LsfStreamRouterTest.
        Frame wrongPriorityForRealtime = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.REALTIME, 3, 2L, 0, 0x27, payload);
        assertRejectedWithoutAdvance(wrongPriorityForRealtime, StreamType.REALTIME);

        Frame pingOnControl = new Frame(FrameType.PING, 0, StreamType.CONTROL, 0, 2L, 0, 0, new byte[0]);
        assertRejectedWithoutAdvance(pingOnControl, StreamType.CONTROL);

        // Cross-stream dependency references are legal after Phase 3.7; same-stream targets at or after
        // the frame's own sequence remain a protocol violation rejected without advancing the sequence.
        long sameStreamFuture = top.lsfstudio.quic.ordering.LsfFrameRef.encodeDependency(StreamType.BULK, 2L);
        Frame dependency = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK, 3, 2L, sameStreamFuture, 0x27, payload);
        assertRejectedWithoutAdvance(dependency, StreamType.BULK);
    }

    private static void assertRejectedWithoutAdvance(Frame frame, StreamType type) {
        LsfConnectionContext context = multiContext();
        EmbeddedChannel channel = new EmbeddedChannel(new LsfFrameInboundHandler(context));
        try {
            assertThrows(DecoderException.class, () -> channel.writeInbound(buf(FrameCodec.encode(frame, LIMITS))));
            assertEquals(2L, context.streamRouter().manager().context(type).expectedInboundSequence(),
                    "a rejected multi-stream frame must not advance " + type);
        } finally {
            channel.finishAndReleaseAll();
            context.close();
        }
    }

    @Test
    void multiStreamModeHasItsOwnSequenceModelAndRejectsSingleStreamSequenceCalls() {
        LsfConnectionContext context = multiContext();
        try {
            assertEquals(TransportMode.QUIC_MULTISTREAM_V2, context.mode());
            assertTrue(context.isMultiStream());
            assertTrue(context.isPacketAware());
            assertTrue(TransportMode.QUIC_MULTISTREAM_V2.isMultiStream());
            assertFalse(TransportMode.QUIC_PACKET_V2.isMultiStream());
            assertThrows(IllegalStateException.class, context::allocateOutboundSequence);
            assertThrows(IllegalStateException.class, () -> context.acceptInboundSequence(2L));
            assertThrows(NullPointerException.class, () -> LsfConnectionContext.negotiatingMultiStream(
                    "example.test", 25565, LIMITS, null, null));
        } finally {
            context.close();
        }
    }
}
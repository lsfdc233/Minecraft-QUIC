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
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfFrameAdapterTest {
    private static LsfConnectionContext activeContext() {
        LsfConnectionContext context = LsfConnectionContext.negotiating(
                TransportMode.QUIC_PACKET_V2, "example.test", 25565, ProtocolLimits.DEFAULT, null);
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

    private static byte[] vanillaFrame(int packetId, byte[] payload) {
        ByteBuf packet = Unpooled.buffer();
        VarInts.write(packet, packetId);
        packet.writeBytes(payload);
        byte[] encoded = bytes(packet);
        packet.release();
        ByteBuf framed = Unpooled.buffer();
        VarInts.write(framed, encoded.length);
        framed.writeBytes(encoded);
        byte[] result = bytes(framed);
        framed.release();
        return result;
    }

    @Test
    void outboundAdapterConvertsPrependerOutputToMinecraftPacketFrame() throws Exception {
        LsfConnectionContext context = activeContext();
        EmbeddedChannel channel = new EmbeddedChannel(new LsfFrameOutboundHandler(context));
        try {
            byte[] payload = new byte[]{0x01, 0x23, (byte) 0xFF, 0x00, 0x7F};
            byte[] vanilla = vanillaFrame(42, payload);
            assertTrue(channel.writeOutbound(buf(vanilla)));
            ByteBuf wire = channel.readOutbound();
            byte[] wireBytes = bytes(wire);
            wire.release();
            Frame frame = FrameCodec.decode(wireBytes);
            assertEquals(FrameType.MINECRAFT_PACKET, frame.frameType());
            assertEquals(0, frame.flags());
            assertEquals(StreamType.CONTROL, frame.streamType());
            assertEquals(0, frame.priority());
            assertEquals(1L, frame.sequence());
            assertEquals(Frame.DEPENDENCY_NONE, frame.dependency());
            assertEquals(42, frame.packetId());
            // Payload is the complete encoded Minecraft packet, including its packet-id VarInt.
            assertArrayEquals(Arrays.copyOfRange(vanilla, 1, vanilla.length), frame.payload());
            assertEquals(2L, context.allocateOutboundSequence()); // outbound handler consumed sequence 1
            assertNull(channel.readOutbound());
            assertFalse(channel.finish());
        } finally {
            channel.finishAndReleaseAll();
            context.close();
        }
    }

    @Test
    void inboundAdapterRestoresVanillaLengthPrefixedPacketAndAdvancesSequence() throws Exception {
        LsfConnectionContext context = activeContext();
        byte[] payload = new byte[300];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 17);
        }
        byte[] vanilla = vanillaFrame(0x1234, payload);
        Frame frame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.CONTROL, 0,
                1L, Frame.DEPENDENCY_NONE, 0x1234, Arrays.copyOfRange(vanilla, 2, vanilla.length));
        byte[] wire = FrameCodec.encode(frame);
        EmbeddedChannel channel = new EmbeddedChannel(new LsfFrameInboundHandler(context));
        try {
            // Feed in two fragments to exercise the streaming decoder inside the handler.
            assertFalse(channel.writeInbound(buf(Arrays.copyOfRange(wire, 0, 3))));
            assertTrue(channel.writeInbound(buf(Arrays.copyOfRange(wire, 3, wire.length))));
            ByteBuf restored = channel.readInbound();
            assertArrayEquals(vanilla, bytes(restored));
            restored.release();
            assertNull(channel.readInbound());
            assertEquals(2L, context.expectedInboundSequence());
            assertFalse(channel.finish());
        } finally {
            channel.finishAndReleaseAll();
            context.close();
        }
    }

    @Test
    void outboundAndInboundAdaptersRoundTripWithoutChangingTheVanillaBytes() throws Exception {
        LsfConnectionContext outboundContext = activeContext();
        LsfConnectionContext inboundContext = activeContext();
        EmbeddedChannel out = new EmbeddedChannel(new LsfFrameOutboundHandler(outboundContext));
        EmbeddedChannel in = new EmbeddedChannel(new LsfFrameInboundHandler(inboundContext));
        try {
            byte[] original = vanillaFrame(0x7F, new byte[]{9, 8, 7, 6, 5, 4, 3, 2, 1});
            assertTrue(out.writeOutbound(buf(original)));
            ByteBuf wire = out.readOutbound();
            byte[] wireBytes = bytes(wire);
            wire.release();
            assertTrue(in.writeInbound(buf(wireBytes)));
            ByteBuf restored = in.readInbound();
            assertArrayEquals(original, bytes(restored));
            restored.release();
            assertNull(in.readInbound());
            assertEquals(2L, inboundContext.expectedInboundSequence());
            assertFalse(out.finish());
            assertFalse(in.finish());
        } finally {
            out.finishAndReleaseAll();
            in.finishAndReleaseAll();
            outboundContext.close();
            inboundContext.close();
        }
    }

    @Test
    void inboundAdapterRejectsPacketIdMismatchSequenceMismatchAndWrongFrameType() throws Exception {
        byte[] payload = new byte[]{1, 2, 3};
        byte[] encoded = vanillaFrame(42, payload);
        // Strip the outer length VarInt: for this small frame it takes exactly one byte.
        byte[] framePayload = Arrays.copyOfRange(encoded, 1, encoded.length);

        LsfConnectionContext badIdContext = activeContext();
        EmbeddedChannel badId = new EmbeddedChannel(new LsfFrameInboundHandler(badIdContext));
        try {
            Frame frame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.CONTROL, 0,
                    1L, Frame.DEPENDENCY_NONE, 43, framePayload);
            assertThrows(DecoderException.class, () -> badId.writeInbound(buf(FrameCodec.encode(frame))));
            assertEquals(1L, badIdContext.expectedInboundSequence(), "rejected frame must not advance the sequence");
        } finally {
            badId.finishAndReleaseAll();
            badIdContext.close();
        }

        LsfConnectionContext badSeqContext = activeContext();
        EmbeddedChannel badSeq = new EmbeddedChannel(new LsfFrameInboundHandler(badSeqContext));
        try {
            Frame frame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.CONTROL, 0,
                    2L, Frame.DEPENDENCY_NONE, 42, framePayload);
            assertThrows(DecoderException.class, () -> badSeq.writeInbound(buf(FrameCodec.encode(frame))));
            assertEquals(1L, badSeqContext.expectedInboundSequence());
        } finally {
            badSeq.finishAndReleaseAll();
            badSeqContext.close();
        }

        LsfConnectionContext wrongTypeContext = activeContext();
        EmbeddedChannel wrongType = new EmbeddedChannel(new LsfFrameInboundHandler(wrongTypeContext));
        try {
            Frame frame = new Frame(FrameType.PING, 0, StreamType.CONTROL, 0,
                    1L, Frame.DEPENDENCY_NONE, 0, new byte[0]);
            assertThrows(DecoderException.class, () -> wrongType.writeInbound(buf(FrameCodec.encode(frame))));
        } finally {
            wrongType.finishAndReleaseAll();
            wrongTypeContext.close();
        }
    }

    @Test
    void packetTransportLimitsCoverTheCompleteVarint21WireRange() {
        assertEquals((1 << 21) - 1, ProtocolLimits.MAX_VARINT21_PACKET);
        assertEquals(ProtocolLimits.MAX_VARINT21_PACKET, ProtocolLimits.PACKET_TRANSPORT.maxPacketSize());
        assertEquals(ProtocolLimits.MAX_VARINT21_PACKET + FrameCodec.MAX_HEADER_BYTES, ProtocolLimits.PACKET_TRANSPORT.maxFrameSize());
        assertTrue(ProtocolLimits.PACKET_TRANSPORT.maxFrameSize() > ProtocolLimits.DEFAULT.maxFrameSize());
        assertEquals(ProtocolLimits.DEFAULT.maxPendingFrames(), ProtocolLimits.PACKET_TRANSPORT.maxPendingFrames());
    }
    @Test
    void prependerParserRejectsMalformedLengthAndPacketId() {
        assertThrows(IOException.class, () -> LsfFrameOutboundHandler.parsePacket(new byte[]{(byte) 0x80}));
        assertThrows(IOException.class, () -> LsfFrameOutboundHandler.parsePacket(new byte[]{0x05, 0x00, 0x01}));
        assertThrows(IOException.class, () -> LsfFrameOutboundHandler.parsePacket(new byte[]{0x00}));
        assertThrows(IOException.class, () -> LsfFrameOutboundHandler.parsePacket(new byte[]{0x02, (byte) 0x80, (byte) 0x80}));
    }
}
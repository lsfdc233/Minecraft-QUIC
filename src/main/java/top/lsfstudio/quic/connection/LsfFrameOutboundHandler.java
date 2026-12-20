package top.lsfstudio.quic.connection;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.io.IOException;
import java.util.Arrays;

/**
 * Outbound Frame v2 adapter, installed BEFORE {@code prepender} in the channel
 * pipeline (so it sees bytes AFTER prepender, per Netty's tail-to-head outbound
 * traversal). It replaces the vanilla length-prefixed wire packet with one LSF
 * MINECRAFT_PACKET frame.
 */
public final class LsfFrameOutboundHandler extends ChannelOutboundHandlerAdapter {
    private final LsfConnectionContext context;

    public LsfFrameOutboundHandler(LsfConnectionContext context) {
        this.context = context;
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (!(msg instanceof ByteBuf buf)) {
            ctx.write(msg, promise);
            return;
        }
        byte[] raw;
        try {
            raw = new byte[buf.readableBytes()];
            buf.readBytes(raw);
        } finally {
            ReferenceCountUtil.release(buf);
        }
        StreamType multiStreamSelection = context.isMultiStream()
                ? LsfOutboundRouting.takeSelection(ctx.channel())
                : null;
        try {
            ParsedPacket packet = parsePacket(raw);
            Frame frame;
            if (context.isMultiStream()) {
                frame = context.streamRouter().newOutboundPacketFrame(
                        multiStreamSelection, packet.packetId(), packet.encoded());
            } else {
                long sequence = context.allocateOutboundSequence();
                frame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.CONTROL, 0,
                        sequence, Frame.DEPENDENCY_NONE, packet.packetId(), packet.encoded());
            }
            byte[] wire = FrameCodec.encode(frame, context.limits());
            ByteBuf out = ctx.alloc().buffer(wire.length);
            out.writeBytes(wire);
            ctx.write(out, promise);
        } catch (Throwable failure) {
            promise.tryFailure(failure);
        }
    }

    private record ParsedPacket(int packetId, byte[] encoded) {
    }

    /**
     * Input is the prepender's output, exactly [VarInt length][encoded packet].
     * The encoded packet starts with the Minecraft packet-id VarInt; its remaining
     * bytes are the payload the vanilla decoder will read after splitter strips length.
     */
    static ParsedPacket parsePacket(byte[] raw) throws IOException {
        VarInts.Read length;
        try {
            length = VarInts.read(raw, 0, raw.length);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid packet length prefix: " + e.getMessage(), e);
        }
        int bodyLength = raw.length - length.nextOffset();
        if (length.value() < 0 || length.value() != bodyLength) {
            throw new IOException("Prepend length " + length.value() + " does not match the remaining " + bodyLength + " bytes");
        }
        byte[] encoded = Arrays.copyOfRange(raw, length.nextOffset(), raw.length);
        if (encoded.length == 0) {
            throw new IOException("Encoded packet has no packet-id VarInt");
        }
        VarInts.Read packetId;
        try {
            packetId = VarInts.read(encoded, 0, encoded.length);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid packet-id VarInt: " + e.getMessage(), e);
        }
        if (packetId.value() < 0) {
            throw new IOException("Packet-id VarInt does not fit a non-negative int: " + packetId.value());
        }
        return new ParsedPacket(packetId.value(), encoded);
    }
}
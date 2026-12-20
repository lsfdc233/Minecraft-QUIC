package top.lsfstudio.quic.connection;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameDecoder;
import top.lsfstudio.quic.protocol.v2.FrameFormatException;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfStreamContext;

import java.util.List;

/**
 * Inbound Frame v2 adapter, installed BEFORE {@code splitter} (head-to-tail:
 * timeout → this handler → splitter). It decodes LSF frames from the raw TCP bytes
 * and hands an ordinary [VarInt length][encoded packet] buffer to the untouched
 * vanilla splitter, so PacketDecoder/ProtocolInfo orchestration stays vanilla.
 */
public final class LsfFrameInboundHandler extends ByteToMessageDecoder {
    private final LsfConnectionContext context;
    private final FrameDecoder decoder;

    public LsfFrameInboundHandler(LsfConnectionContext context) {
        this.context = context;
        this.decoder = new FrameDecoder(context.limits());
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
        if (!in.isReadable()) {
            return;
        }
        byte[] bytes = new byte[in.readableBytes()];
        in.readBytes(bytes);
        for (Frame frame : decoder.feed(bytes)) {
            out.add(toVanillaFrame(ctx, frame));
        }
    }

    private ByteBuf toVanillaFrame(ChannelHandlerContext ctx, Frame frame) throws FrameFormatException {
        LsfStreamContext streamContext = null;
        if (context.isMultiStream()) {
            if (frame.frameType() != FrameType.MINECRAFT_PACKET) {
                throw new FrameFormatException(FrameFormatException.ErrorCode.UNSUPPORTED_FRAME_TYPE,
                        "Phase 2D data path only accepts MINECRAFT_PACKET, got " + frame.frameType());
            }
            try {
                streamContext = context.streamRouter().validateInboundData(frame.streamType(), frame);
            } catch (RuntimeException e) {
                throw new FrameFormatException(FrameFormatException.ErrorCode.UNSUPPORTED_STREAM_TYPE,
                        "Multi-stream frame rejected by stream router: " + e.getMessage());
            }
        } else {
            if (frame.frameType() != FrameType.MINECRAFT_PACKET) {
                throw new FrameFormatException(FrameFormatException.ErrorCode.UNSUPPORTED_FRAME_TYPE,
                        "Phase 2C single-stream mode only accepts MINECRAFT_PACKET, got " + frame.frameType());
            }
            if (frame.streamType() != StreamType.CONTROL) {
                throw new FrameFormatException(FrameFormatException.ErrorCode.UNSUPPORTED_STREAM_TYPE,
                        "Phase 2C uses CONTROL for the single stream, got " + frame.streamType());
            }
            if (frame.priority() != 0) {
                throw new FrameFormatException(FrameFormatException.ErrorCode.INVALID_PRIORITY,
                        "Phase 2C single-stream mode expects priority 0, got " + frame.priority());
            }
        }
        byte[] payload = frame.payload();

        if (payload.length == 0) {
            throw new FrameFormatException(FrameFormatException.ErrorCode.INVALID_PACKET_ID,
                    "MINECRAFT_PACKET payload is empty");
        }
        VarInts.Read packetId;
        try {
            packetId = VarInts.read(payload, 0, payload.length);
        } catch (IllegalArgumentException e) {
            throw new FrameFormatException(FrameFormatException.ErrorCode.INVALID_PACKET_ID,
                    "Payload does not start with a packet-id VarInt: " + e.getMessage());
        }
        if (packetId.value() != frame.packetId()) {
            throw new FrameFormatException(FrameFormatException.ErrorCode.INVALID_PACKET_ID,
                    "Frame packetId " + frame.packetId() + " does not match payload packetId " + packetId.value());
        }
        // Commit the sequence only after every field of this frame has been validated, so a
        // rejected frame cannot advance the expected-sequence state. Multi-stream uses the
        // per-StreamType context's own inbound counter, independent of other streams.
        boolean sequenceOk;
        long expected;
        if (streamContext != null) {
            expected = streamContext.expectedInboundSequence();
            sequenceOk = streamContext.acceptInboundSequence(frame.sequence());
        } else {
            expected = context.expectedInboundSequence();
            sequenceOk = context.acceptInboundSequence(frame.sequence());
        }
        if (!sequenceOk) {
            throw new FrameFormatException(FrameFormatException.ErrorCode.INVALID_SEQUENCE,
                    "Expected sequence " + expected + " for " + frame.streamType() + " context " + context.id()
                            + ", got " + frame.sequence());
        }
        if (streamContext != null) {
            streamContext.recordInboundDataFrame(payload.length);
        }
        ByteBuf buffer = ctx.alloc().buffer(payload.length + 5);
        VarInts.write(buffer, payload.length);
        buffer.writeBytes(payload);
        return buffer;
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        context.onChannelInactive();
        super.channelInactive(ctx);
    }
}
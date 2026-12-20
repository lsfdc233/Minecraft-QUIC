package top.lsfstudio.quic.protocol.v2;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Objects;

/**
 * Length-delimited LSF v2 frame codec. See docs/protocol/frame-format.md for the wire
 * format and invariants.
 */
public final class FrameCodec {
    public static final int MAGIC = 0x4C53; // 'L' 'S'
    public static final int MAGIC_HIGH = 0x4C;
    public static final int MAGIC_LOW = 0x53;
    public static final int FIXED_HEADER_SIZE = 15;
    public static final int MAX_VARINT_BYTES = 5;
    public static final int MAX_HEADER_BYTES = FIXED_HEADER_SIZE + MAX_VARINT_BYTES + MAX_VARINT_BYTES;

    private FrameCodec() {
    }

    /** Encodes one frame with the default limits. */
    public static byte[] encode(Frame frame) throws FrameFormatException {
        return encode(frame, ProtocolLimits.DEFAULT);
    }

    /** Encodes one frame. Oversized inputs are rejected, never silently truncated. */
    public static byte[] encode(Frame frame, ProtocolLimits limits) throws FrameFormatException {
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(limits, "limits");
        byte[] payload = frame.payload();
        if (payload.length > limits.maxPacketSize()) {
            throw new FrameFormatException(FrameFormatException.ErrorCode.PAYLOAD_TOO_LARGE,
                    "payload of " + payload.length + " bytes exceeds maxPacketSize=" + limits.maxPacketSize());
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limits.maxFrameSize(), FIXED_HEADER_SIZE + 10 + payload.length));
        out.write(MAGIC_HIGH);
        out.write(MAGIC_LOW);
        out.write(ProtocolVersion.CURRENT);
        out.write(frame.frameType().wireId());
        out.write(frame.flags());
        out.write(frame.streamType().wireId());
        out.write(frame.priority());
        writeUInt32(out, frame.sequence());
        writeUInt32(out, frame.dependency());
        writeVarInt(out, frame.packetId());
        writeVarInt(out, payload.length);
        out.write(payload, 0, payload.length);

        byte[] encoded = out.toByteArray();
        if (encoded.length > limits.maxFrameSize()) {
            throw new FrameFormatException(FrameFormatException.ErrorCode.FRAME_TOO_LARGE,
                    "encoded frame of " + encoded.length + " bytes exceeds maxFrameSize=" + limits.maxFrameSize());
        }
        return encoded;
    }

    /** Decodes exactly one frame (no trailing bytes and no second frame). */
    public static Frame decode(byte[] bytes) throws FrameFormatException {
        return decode(bytes, ProtocolLimits.DEFAULT);
    }

    /** Decodes exactly one frame (no trailing bytes and no second frame). */
    public static Frame decode(byte[] bytes, ProtocolLimits limits) throws FrameFormatException {
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(limits, "limits");
        FrameDecoder decoder = new FrameDecoder(limits);
        List<Frame> frames = decoder.feed(bytes);
        if (frames.isEmpty()) {
            throw new FrameFormatException(FrameFormatException.ErrorCode.TRUNCATED_FRAME,
                    "input contains no complete frame (" + bytes.length + " bytes)");
        }
        if (frames.size() != 1 || decoder.hasBufferedData()) {
            throw new FrameFormatException(FrameFormatException.ErrorCode.TRAILING_DATA,
                    "expected exactly one frame, got " + frames.size() + " plus " + decoder.bufferedBytes() + " trailing bytes");
        }
        return frames.get(0);
    }

    static void writeUInt32(ByteArrayOutputStream out, long value) throws FrameFormatException {
        if (value < 0 || value > Frame.MAX_UINT32) {
            throw new FrameFormatException(FrameFormatException.ErrorCode.INVALID_SEQUENCE,
                    "uint32 field out of range: " + value);
        }
        out.write((int) ((value >>> 24) & 0xFF));
        out.write((int) ((value >>> 16) & 0xFF));
        out.write((int) ((value >>> 8) & 0xFF));
        out.write((int) (value & 0xFF));
    }

    static void writeVarInt(ByteArrayOutputStream out, int value) {
        int v = value;
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }
}

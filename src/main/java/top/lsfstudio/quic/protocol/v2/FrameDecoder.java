package top.lsfstudio.quic.protocol.v2;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Incremental decoder for a byte stream of LSF v2 frames. It accepts arbitrary
 * ByteBuffer fragmentation and multiple complete frames in one feed. Not thread-safe;
 * use one decoder per stream/direction.
 */
public final class FrameDecoder {
    private final ProtocolLimits limits;
    private byte[] buffer = new byte[256];
    private int length;

    public FrameDecoder(ProtocolLimits limits) {
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    /** Feeds one chunk; returns every frame completed by this call. */
    public List<Frame> feed(byte[] bytes) throws FrameFormatException {
        Objects.requireNonNull(bytes, "bytes");
        return feed(ByteBuffer.wrap(bytes));
    }

    /** Feeds the remaining bytes of the buffer; consumes every byte supplied. */
    public List<Frame> feed(ByteBuffer source) throws FrameFormatException {
        Objects.requireNonNull(source, "source");
        List<Frame> frames = new ArrayList<>();
        drain(frames);
        while (source.hasRemaining()) {
            int maximumBuffered = limits.maxFrameSize() + FrameCodec.MAX_HEADER_BYTES;
            int space = maximumBuffered - length;
            if (space <= 0) {
                throw new FrameFormatException(FrameFormatException.ErrorCode.FRAME_TOO_LARGE,
                        "buffer contains " + length + " bytes but no complete frame (maxFrameSize=" + limits.maxFrameSize() + ")");
            }
            int toCopy = Math.min(space, source.remaining());
            ensureCapacity(length + toCopy);
            source.get(buffer, length, toCopy);
            length += toCopy;
            drain(frames);
        }
        return frames;
    }

    public int bufferedBytes() {
        return length;
    }

    public boolean hasBufferedData() {
        return length > 0;
    }

    /** Drops any partial frame (used only when the stream is being discarded). */
    public void reset() {
        length = 0;
    }

    private void ensureCapacity(int required) {
        if (required > buffer.length) {
            int next = buffer.length;
            while (next < required) {
                next = (int) Math.min((long) next * 2, (long) limits.maxFrameSize() + FrameCodec.MAX_HEADER_BYTES);
                if (next < required) {
                    next = required;
                }
            }
            buffer = Arrays.copyOf(buffer, next);
        }
    }

    private void drain(List<Frame> frames) throws FrameFormatException {
        while (length > 0) {
            int consumed = tryConsume(frames);
            if (consumed == 0) {
                return; // incomplete header or payload; wait for more bytes
            }
            System.arraycopy(buffer, consumed, buffer, 0, length - consumed);
            length -= consumed;
        }
    }

    /** Returns consumed bytes, 0 when more data is needed, or throws on malformed input. */
    private int tryConsume(List<Frame> frames) throws FrameFormatException {
        if (buffer[0] != (byte) FrameCodec.MAGIC_HIGH) {
            throw malformed(FrameFormatException.ErrorCode.BAD_MAGIC, "magic byte 0 is not 'L'");
        }
        if (length >= 2 && buffer[1] != (byte) FrameCodec.MAGIC_LOW) {
            throw malformed(FrameFormatException.ErrorCode.BAD_MAGIC, "magic byte 1 is not 'S'");
        }
        if (length >= 3 && (buffer[2] & 0xFF) != ProtocolVersion.CURRENT) {
            throw malformed(FrameFormatException.ErrorCode.UNSUPPORTED_VERSION,
                    "unsupported protocol version " + (buffer[2] & 0xFF) + " (expected " + ProtocolVersion.CURRENT + ")");
        }
        if (length < FrameCodec.FIXED_HEADER_SIZE) {
            return 0;
        }

        FrameType frameType;
        try {
            frameType = FrameType.fromWireId(buffer[3] & 0xFF);
        } catch (IllegalArgumentException e) {
            throw malformed(FrameFormatException.ErrorCode.UNSUPPORTED_FRAME_TYPE, e.getMessage());
        }
        int flags = buffer[4] & 0xFF;
        if (flags != 0) {
            throw malformed(FrameFormatException.ErrorCode.UNSUPPORTED_FLAGS,
                    "no v2 frame flags are defined; received flags=0x" + Integer.toHexString(flags));
        }
        StreamType streamType;
        try {
            streamType = StreamType.fromWireId(buffer[5] & 0xFF);
        } catch (IllegalArgumentException e) {
            throw malformed(FrameFormatException.ErrorCode.UNSUPPORTED_STREAM_TYPE, e.getMessage());
        }
        int priority = buffer[6] & 0xFF;
        if (priority > Frame.MAX_PRIORITY) {
            throw malformed(FrameFormatException.ErrorCode.INVALID_PRIORITY, "priority " + priority + " is not in 0..3");
        }
        long sequence = readUInt32(7);
        if (sequence == 0) {
            throw malformed(FrameFormatException.ErrorCode.INVALID_SEQUENCE, "sequence 0 is reserved (valid sequences start at 1)");
        }
        long dependency = readUInt32(11);
        if (dependency < 0 || dependency > Frame.MAX_UINT32) {
            throw malformed(FrameFormatException.ErrorCode.INVALID_DEPENDENCY, "dependency out of uint32 range");
        }

        VarInt packetId = tryReadVarInt(15);
        if (packetId == null) {
            return 0;
        }
        if (packetId.value > Integer.MAX_VALUE) {
            throw malformed(FrameFormatException.ErrorCode.INVALID_PACKET_ID, "packetId " + packetId.value + " exceeds signed 32-bit range");
        }
        VarInt payloadLength = tryReadVarInt(packetId.next);
        if (payloadLength == null) {
            return 0;
        }
        if (payloadLength.value > Integer.MAX_VALUE || payloadLength.value > limits.maxPacketSize()) {
            throw malformed(FrameFormatException.ErrorCode.PAYLOAD_TOO_LARGE,
                    "declared payload length " + payloadLength.value + " exceeds maxPacketSize=" + limits.maxPacketSize());
        }
        int headerLength = payloadLength.next;
        long totalLength = (long) headerLength + payloadLength.value;
        if (totalLength > limits.maxFrameSize()) {
            throw malformed(FrameFormatException.ErrorCode.FRAME_TOO_LARGE,
                    "declared frame length " + totalLength + " exceeds maxFrameSize=" + limits.maxFrameSize());
        }
        if (totalLength > length) {
            return 0;
        }

        int total = (int) totalLength;
        byte[] payload = Arrays.copyOfRange(buffer, headerLength, total);
        frames.add(new Frame(frameType, flags, streamType, priority, sequence, dependency, (int) packetId.value, payload));
        return total;
    }

    private long readUInt32(int offset) {
        return ((long) (buffer[offset] & 0xFF) << 24)
                | ((long) (buffer[offset + 1] & 0xFF) << 16)
                | ((long) (buffer[offset + 2] & 0xFF) << 8)
                | (long) (buffer[offset + 3] & 0xFF);
    }

    /** Returns null when a complete VarInt has not arrived yet. Rejects malformed/non-canonical encodings. */
    private VarInt tryReadVarInt(int offset) throws FrameFormatException {
        long value = 0;
        for (int i = 0; i < FrameCodec.MAX_VARINT_BYTES; i++) {
            if (offset + i >= length) {
                return null;
            }
            int b = buffer[offset + i] & 0xFF;
            if (i == 4 && (b & 0xF0) != 0) {
                throw malformed(FrameFormatException.ErrorCode.VARINT_OVERFLOW, "VarInt exceeds 32 bits or has a sixth byte");
            }
            value |= (long) (b & 0x7F) << (7 * i);
            if ((b & 0x80) == 0) {
                if (i > 0 && b == 0) {
                    throw malformed(FrameFormatException.ErrorCode.VARINT_MALFORMED, "non-canonical overlong VarInt");
                }
                return new VarInt(value, offset + i + 1);
            }
        }
        throw malformed(FrameFormatException.ErrorCode.VARINT_OVERFLOW, "VarInt exceeds 5 bytes");
    }

    private static FrameFormatException malformed(FrameFormatException.ErrorCode code, String message) {
        return new FrameFormatException(code, message);
    }

    private record VarInt(long value, int next) {
    }
}

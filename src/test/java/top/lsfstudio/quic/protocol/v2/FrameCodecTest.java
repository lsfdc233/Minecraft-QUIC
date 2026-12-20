package top.lsfstudio.quic.protocol.v2;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FrameCodecTest {
    private static Frame frame(FrameType type, StreamType stream, int priority, long seq, long dep, int packetId, byte... payload) {
        return new Frame(type, 0, stream, priority, seq, dep, packetId, payload);
    }

    @FunctionalInterface
    private interface ThrowingRunnable { void run() throws Exception; }

    private static void assertCode(FrameFormatException.ErrorCode expected, ThrowingRunnable action) {
        FrameFormatException e = assertThrows(FrameFormatException.class, action::run);
        assertEquals(expected, e.errorCode(), e.getMessage());
    }

    private static void assertDecodeCode(FrameFormatException.ErrorCode expected, byte[] bytes) {
        FrameFormatException e = assertThrows(FrameFormatException.class, () -> FrameCodec.decode(bytes));
        assertEquals(expected, e.errorCode(), e.getMessage());
    }

    private static byte[] rawHeader(int frameType, int flags, int streamType, int priority, long sequence, long dependency, byte... tail) {
        ByteBuffer b = ByteBuffer.allocate(FrameCodec.FIXED_HEADER_SIZE + tail.length);
        b.put((byte) 0x4C).put((byte) 0x53).put((byte) ProtocolVersion.CURRENT)
                .put((byte) frameType).put((byte) flags).put((byte) streamType).put((byte) priority)
                .putInt((int) sequence).putInt((int) dependency).put(tail);
        return b.array();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    @Test
    void encodesTheDocumentedWireLayout() throws Exception {
        byte[] encoded = FrameCodec.encode(frame(FrameType.MINECRAFT_PACKET, StreamType.REALTIME, 0,
                0x01020304L, 0, 42, (byte) 0xAA, (byte) 0xBB));
        byte[] expected = {
                0x4C, 0x53, 0x02, 0x01, 0x00, 0x01, 0x00,
                0x01, 0x02, 0x03, 0x04,
                0x00, 0x00, 0x00, 0x00,
                0x2A, 0x02, (byte) 0xAA, (byte) 0xBB
        };
        assertArrayEquals(expected, encoded);
        assertEquals(expected.length, FrameCodec.FIXED_HEADER_SIZE + 4);
        assertEquals(new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.REALTIME, 0, 0x01020304L, 0, 42,
                new byte[]{(byte) 0xAA, (byte) 0xBB}), FrameCodec.decode(encoded));
    }

    @Test
    void roundTripsEveryFrameAndStreamTypeAtAllPriorities() throws Exception {
        for (FrameType type : FrameType.values()) {
            for (StreamType stream : StreamType.values()) {
                for (int priority = 0; priority <= Frame.MAX_PRIORITY; priority++) {
                    Frame original = new Frame(type, 0, stream, priority, 1, 0, 0, new byte[]{(byte) (priority + 1)});
                    assertEquals(original, FrameCodec.decode(FrameCodec.encode(original)));
                }
            }
        }
    }

    @Test
    void roundTripsBoundaryNumbersAndEmptyPayload() throws Exception {
        long[] sequences = {1L, 2L, 0x80L, 0x3FFFL, 0x4000L, 0xFFFF_FFFFL};
        int[] packetIds = {0, 1, 127, 128, 16383, 16384, Integer.MAX_VALUE};
        for (long seq : sequences) {
            for (int id : packetIds) {
                Frame original = frame(FrameType.PING, StreamType.BULK, 3, seq, seq == 1 ? 0 : 4_294_967_294L, id);
                assertEquals(original, FrameCodec.decode(FrameCodec.encode(original)));
            }
        }
        Frame zeroPayload = frame(FrameType.MINECRAFT_PACKET, StreamType.CONTROL, 2, 7, 0xFFFF_FFFFL, 0);
        assertEquals(zeroPayload, FrameCodec.decode(FrameCodec.encode(zeroPayload)));
    }

    @Test
    void payloadIsDefensivelyCopiedAndFieldsAreValidated() {
        byte[] original = {1, 2, 3};
        Frame f = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.ENTITY, 1, 1, 0, 0, original);
        original[0] = 9;
        assertArrayEquals(new byte[]{1, 2, 3}, f.payload());
        byte[] got = f.payload();
        got[1] = 9;
        assertArrayEquals(new byte[]{1, 2, 3}, f.payload());
        assertThrows(IllegalArgumentException.class, () -> new Frame(FrameType.MINECRAFT_PACKET, 1, StreamType.ENTITY, 1, 1, 0, 0, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.ENTITY, 4, 1, 0, 0, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.ENTITY, 1, 0, 0, 0, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.ENTITY, 1, 0x1_0000_0000L, 0, 0, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.ENTITY, 1, 1, -1, 0, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.ENTITY, 1, 1, 0, -1, new byte[0]));
    }

    @Test
    void rejectsOversizedPayloadAndOversizedFrameOnEncode() {
        Frame small = frame(FrameType.MINECRAFT_PACKET, StreamType.CONTROL, 0, 1, 0, 0, new byte[5]);
        FrameFormatException payload = assertThrows(FrameFormatException.class,
                () -> FrameCodec.encode(small, ProtocolLimits.ofFrameAndPacket(200, 4)));
        assertEquals(FrameFormatException.ErrorCode.PAYLOAD_TOO_LARGE, payload.errorCode());

        Frame twenty = frame(FrameType.PING, StreamType.CONTROL, 0, 1, 0, 0, new byte[20]);
        byte[] encoded = assertDoesNotThrow(() -> FrameCodec.encode(twenty, ProtocolLimits.ofFrameAndPacket(37, 100)));
        assertEquals(37, encoded.length);
        FrameFormatException frame = assertThrows(FrameFormatException.class,
                () -> FrameCodec.encode(twenty, ProtocolLimits.ofFrameAndPacket(36, 100)));
        assertEquals(FrameFormatException.ErrorCode.FRAME_TOO_LARGE, frame.errorCode());
    }

    @Test
    void rejectsMalformedFixedHeaderFields() throws Exception {
        byte[] valid = FrameCodec.encode(frame(FrameType.MINECRAFT_PACKET, StreamType.CONTROL, 0, 1, 0, 0, new byte[0]));
        byte[] bad = valid.clone(); bad[0] = 0;
        assertDecodeCode(FrameFormatException.ErrorCode.BAD_MAGIC, bad);
        bad = valid.clone(); bad[1] = 0;
        assertDecodeCode(FrameFormatException.ErrorCode.BAD_MAGIC, bad);
        bad = valid.clone(); bad[2] = 3;
        assertDecodeCode(FrameFormatException.ErrorCode.UNSUPPORTED_VERSION, bad);
        bad = valid.clone(); bad[3] = 99;
        assertDecodeCode(FrameFormatException.ErrorCode.UNSUPPORTED_FRAME_TYPE, bad);
        bad = valid.clone(); bad[4] = 1;
        assertDecodeCode(FrameFormatException.ErrorCode.UNSUPPORTED_FLAGS, bad);
        bad = valid.clone(); bad[5] = 99;
        assertDecodeCode(FrameFormatException.ErrorCode.UNSUPPORTED_STREAM_TYPE, bad);
        bad = valid.clone(); bad[6] = 4;
        assertDecodeCode(FrameFormatException.ErrorCode.INVALID_PRIORITY, bad);
        bad = valid.clone(); Arrays.fill(bad, 7, 11, (byte) 0);
        assertDecodeCode(FrameFormatException.ErrorCode.INVALID_SEQUENCE, bad);
    }

    @Test
    void rejectsTruncationTrailingDataAndSecondFrame() throws Exception {
        byte[] one = FrameCodec.encode(frame(FrameType.MINECRAFT_PACKET, StreamType.BULK, 2, 9, 0, 1, new byte[]{4, 5, 6, 7}));
        assertCode(FrameFormatException.ErrorCode.TRUNCATED_FRAME, () -> FrameCodec.decode(Arrays.copyOf(one, one.length - 1)));
        assertCode(FrameFormatException.ErrorCode.TRUNCATED_FRAME, () -> FrameCodec.decode(Arrays.copyOf(one, 3)));
        assertCode(FrameFormatException.ErrorCode.BAD_MAGIC, () -> FrameCodec.decode(concat(one, new byte[]{0x00})));
        assertCode(FrameFormatException.ErrorCode.TRAILING_DATA, () -> FrameCodec.decode(concat(one, one)));
        assertCode(FrameFormatException.ErrorCode.TRUNCATED_FRAME, () -> FrameCodec.decode(new byte[0]));
    }

    @Test
    void rejectsVarIntOverflowNonCanonicalAndHugeValues() {
        byte[] overflow = rawHeader(1, 0, 0, 0, 1, 0,
                (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF);
        assertCode(FrameFormatException.ErrorCode.VARINT_OVERFLOW, () -> FrameCodec.decode(overflow));
        byte[] nonCanonical = rawHeader(1, 0, 0, 0, 1, 0, (byte) 0x80, (byte) 0x00, (byte) 0x00);
        assertCode(FrameFormatException.ErrorCode.VARINT_MALFORMED, () -> FrameCodec.decode(nonCanonical));
        byte[] hugePacketId = rawHeader(1, 0, 0, 0, 1, 0, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x08, (byte) 0x00);
        assertCode(FrameFormatException.ErrorCode.INVALID_PACKET_ID, () -> FrameCodec.decode(hugePacketId));
        byte[] hugeLength = rawHeader(1, 0, 0, 0, 1, 0, (byte) 0x00, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0x7F);
        assertCode(FrameFormatException.ErrorCode.VARINT_OVERFLOW, () -> FrameCodec.decode(hugeLength));
        byte[] allOnesPacketId = rawHeader(1, 0, 0, 0, 1, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0x0F, (byte) 0x00);
        assertCode(FrameFormatException.ErrorCode.INVALID_PACKET_ID, () -> FrameCodec.decode(allOnesPacketId));
    }

    @Test
    void decoderRejectsDeclaredOversizeWithoutWaitingForPayload() throws Exception {
        byte[] full = FrameCodec.encode(frame(FrameType.PING, StreamType.CONTROL, 0, 1, 0, 0, new byte[300]));
        FrameDecoder decoder = new FrameDecoder(ProtocolLimits.ofFrameAndPacket(1000, 100));
        assertCode(FrameFormatException.ErrorCode.PAYLOAD_TOO_LARGE, () -> decoder.feed(Arrays.copyOf(full, 18)));

        byte[] full2 = FrameCodec.encode(frame(FrameType.PING, StreamType.CONTROL, 0, 1, 0, 0, new byte[400]));
        FrameDecoder decoder2 = new FrameDecoder(ProtocolLimits.ofFrameAndPacket(100, 1000));
        assertCode(FrameFormatException.ErrorCode.FRAME_TOO_LARGE, () -> decoder2.feed(Arrays.copyOf(full2, 18)));
    }

    @Test
    void packetEnvelopeRoundTripsThroughAFrame() throws Exception {
        Frame original = frame(FrameType.MINECRAFT_PACKET, StreamType.INTERACTION, 1, 0xFFFF_FFFFL, 7, 0x4000, new byte[]{1, 2, 3});
        PacketEnvelope envelope = PacketEnvelope.fromFrame(original);
        assertEquals(original, envelope.toFrame());
        assertEquals(original, FrameCodec.decode(FrameCodec.encode(envelope.toFrame())));
        assertEquals(envelope, PacketEnvelope.fromFrame(FrameCodec.decode(FrameCodec.encode(original))));
    }

    @Test
    void limitsUsePlanDefaultsAndRejectInvalidCombinations() {
        ProtocolLimits d = ProtocolLimits.DEFAULT;
        assertEquals(1_048_576, d.maxFrameSize());
        assertEquals(1_048_576, d.maxPacketSize());
        assertEquals(4096, d.maxPendingFrames());
        assertEquals(16_777_216L, d.maxConnectionQueuedBytes());
        assertEquals(4_194_304L, d.maxStreamQueuedBytes());
        assertEquals(250L, d.maxDependencyWaitMs());
        assertThrows(IllegalArgumentException.class, () -> new ProtocolLimits(25, 10, 1, 100, 50, 100));
        assertThrows(IllegalArgumentException.class, () -> new ProtocolLimits(100, -1, 1, 100, 50, 100));
        assertThrows(IllegalArgumentException.class, () -> new ProtocolLimits(100, 10, 0, 100, 50, 100));
        assertThrows(IllegalArgumentException.class, () -> new ProtocolLimits(100, 10, 1, 100, 101, 100));
        assertThrows(IllegalArgumentException.class, () -> new ProtocolLimits(100, 10, 1, 100, 50, 0));
    }
}
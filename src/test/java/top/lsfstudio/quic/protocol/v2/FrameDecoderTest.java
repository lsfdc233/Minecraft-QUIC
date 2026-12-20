package top.lsfstudio.quic.protocol.v2;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrameDecoderTest {
    private static Frame frame(int sequence, int payloadLength) {
        byte[] payload = new byte[payloadLength];
        for (int i = 0; i < payloadLength; i++) {
            payload[i] = (byte) (sequence * 31 + i);
        }
        return new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.REALTIME, sequence % 4,
                (sequence % 0xFFFF_FFFFL) + 1, sequence % 3 == 0 ? 0 : 7, sequence, payload);
    }

    private static byte[] concat(List<byte[]> parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }

    @Test
    void decodesOneByteAtATime() throws Exception {
        Frame original = frame(7, 77);
        byte[] encoded = FrameCodec.encode(original);
        FrameDecoder decoder = new FrameDecoder(ProtocolLimits.DEFAULT);
        List<Frame> decoded = new ArrayList<>();
        for (int i = 0; i < encoded.length; i++) {
            decoded.addAll(decoder.feed(new byte[]{encoded[i]}));
            if (i < encoded.length - 1) {
                assertTrue(decoded.isEmpty());
                assertEquals(i + 1, decoder.bufferedBytes());
            }
        }
        assertEquals(List.of(original), decoded);
        assertFalse(decoder.hasBufferedData());
    }

    @Test
    void worksForEverySplitPointOfAFrame() throws Exception {
        Frame original = frame(11, 300);
        byte[] encoded = FrameCodec.encode(original);
        for (int split = 0; split <= encoded.length; split++) {
            FrameDecoder decoder = new FrameDecoder(ProtocolLimits.DEFAULT);
            List<Frame> first = decoder.feed(java.util.Arrays.copyOfRange(encoded, 0, split));
            List<Frame> second = decoder.feed(java.util.Arrays.copyOfRange(encoded, split, encoded.length));
            List<Frame> combined = new ArrayList<>(first);
            combined.addAll(second);
            assertEquals(List.of(original), combined, "split at " + split);
            assertFalse(decoder.hasBufferedData());
        }
    }

    @Test
    void decodesManyFramesAcrossRandomChunkBoundaries() throws Exception {
        List<Frame> originals = new ArrayList<>();
        List<byte[]> encodedParts = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            Frame original = frame(i + 1, i * 13 % 500);
            originals.add(original);
            encodedParts.add(FrameCodec.encode(original));
        }
        byte[] wire = concat(encodedParts);
        FrameDecoder decoder = new FrameDecoder(ProtocolLimits.DEFAULT);
        List<Frame> decoded = new ArrayList<>();
        Random random = new Random(20261220L);
        int offset = 0;
        while (offset < wire.length) {
            int chunk = 1 + random.nextInt(23);
            int end = Math.min(wire.length, offset + chunk);
            decoded.addAll(decoder.feed(java.util.Arrays.copyOfRange(wire, offset, end)));
            offset = end;
        }
        assertEquals(originals, decoded);
        assertFalse(decoder.hasBufferedData());
        assertEquals(0, decoder.bufferedBytes());
    }

    @Test
    void consumesDirectByteBuffersAndMultipleFramesInOneFeed() throws Exception {
        Frame a = frame(1, 3);
        Frame b = frame(2, 0);
        byte[] encoded = concat(List.of(FrameCodec.encode(a), FrameCodec.encode(b)));
        ByteBuffer direct = ByteBuffer.allocateDirect(encoded.length);
        direct.put(encoded).flip();
        FrameDecoder decoder = new FrameDecoder(ProtocolLimits.DEFAULT);
        assertEquals(List.of(a, b), decoder.feed(direct));
        assertFalse(direct.hasRemaining());
        assertEquals(0, decoder.bufferedBytes());
    }

    @Test
    void emptyFeedsAreHarmlessAndResetDropsPartialData() throws Exception {
        byte[] encoded = FrameCodec.encode(frame(4, 20));
        FrameDecoder decoder = new FrameDecoder(ProtocolLimits.DEFAULT);
        assertTrue(decoder.feed(new byte[0]).isEmpty());
        assertTrue(decoder.feed(ByteBuffer.allocate(0)).isEmpty());
        assertTrue(decoder.feed(java.util.Arrays.copyOf(encoded, 10)).isEmpty());
        assertEquals(10, decoder.bufferedBytes());
        decoder.reset();
        assertEquals(0, decoder.bufferedBytes());
        assertEquals(List.of(frame(4, 20)), decoder.feed(encoded));
    }

    @Test
    void reportsBadMagicAndUnsupportedVersionEarly() {
        FrameDecoder decoder = new FrameDecoder(ProtocolLimits.DEFAULT);
        FrameFormatException badMagic = assertThrows(FrameFormatException.class, () -> decoder.feed(new byte[]{0x00}));
        assertEquals(FrameFormatException.ErrorCode.BAD_MAGIC, badMagic.errorCode());

        FrameDecoder decoder2 = new FrameDecoder(ProtocolLimits.DEFAULT);
        FrameFormatException badVersion = assertThrows(FrameFormatException.class, () -> decoder2.feed(new byte[]{0x4C, 0x53, 0x03}));
        assertEquals(FrameFormatException.ErrorCode.UNSUPPORTED_VERSION, badVersion.errorCode());
    }

    @Test
    void rejectsTrailingGarbageAfterGoodFrameInsteadOfSilentlyDroppingIt() throws Exception {
        byte[] good = FrameCodec.encode(frame(1, 2));
        byte[] withGarbage = concat(List.of(good, new byte[]{0x00}));
        FrameDecoder decoder = new FrameDecoder(ProtocolLimits.DEFAULT);
        FrameFormatException e = assertThrows(FrameFormatException.class, () -> decoder.feed(withGarbage));
        assertEquals(FrameFormatException.ErrorCode.BAD_MAGIC, e.errorCode());
    }

    @Test
    void doesNotBufferMoreThanTheFrameLimitPlusMaxHeaderForAnIncompleteFrame() throws Exception {
        // Header claims a payload larger than maxPacketSize: must be rejected as soon as the header arrives.
        byte[] encoded = FrameCodec.encode(frame(3, 300));
        FrameDecoder decoder = new FrameDecoder(ProtocolLimits.ofFrameAndPacket(1000, 100));
        FrameFormatException e = assertThrows(FrameFormatException.class, () -> decoder.feed(java.util.Arrays.copyOf(encoded, 18)));
        assertEquals(FrameFormatException.ErrorCode.PAYLOAD_TOO_LARGE, e.errorCode());
    }

    @Test
    void protocolValueTypesRejectUnknownIdsAndReportWireIds() {
        for (FrameType type : FrameType.values()) {
            assertEquals(type, FrameType.fromWireId(type.wireId()));
        }
        for (StreamType type : StreamType.values()) {
            assertEquals(type, StreamType.fromWireId(type.wireId()));
        }
        assertThrows(IllegalArgumentException.class, () -> FrameType.fromWireId(99));
        assertThrows(IllegalArgumentException.class, () -> StreamType.fromWireId(99));
        assertEquals(2, ProtocolVersion.CURRENT);
    }
}

package top.lsfstudio.quic.protocol.v2;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Phase 4 fault-injection: hostile random/truncated frame bytes must only be rejected with FrameFormatException. */
class FrameDecoderHostileInputTest {
    @Test
    void randomAndMagicPrefixedBuffersOnlyThrowFrameFormatException() {
        Random random = new Random(0x4C535141L);
        int rejected = 0;
        for (int i = 0; i < 5000; i++) {
            byte[] data = new byte[random.nextInt(96)];
            random.nextBytes(data);
            if (i % 2 == 0 && data.length >= 4) {
                data[0] = (byte) FrameCodec.MAGIC_HIGH;
                data[1] = (byte) FrameCodec.MAGIC_LOW;
                data[2] = ProtocolVersion.CURRENT;
                data[3] = (byte) random.nextInt(8); // possibly unknown FrameType
            }
            try {
                FrameDecoder decoder = new FrameDecoder(ProtocolLimits.DEFAULT);
                List<Frame> frames = decoder.feed(data);
                for (Frame frame : frames) {
                    assertTrue(frame.sequence() >= Frame.SEQUENCE_START);
                }
            } catch (FrameFormatException expected) {
                rejected++;
            } catch (RuntimeException unexpected) {
                throw new AssertionError("hostile input leaked unchecked exception at iteration " + i
                        + " bytes=" + Arrays.toString(data), unexpected);
            }
        }
        assertTrue(rejected > 1000, "random hostile bytes should mostly be rejected; rejected=" + rejected);
    }

    @Test
    void everyTruncationOfAValidEncodingIsRejectedWithoutUncheckedException() throws Exception {
        byte[] payload = new byte[]{0x3F, 1, 2, 3, 4};
        byte[] valid = FrameCodec.encode(new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK,
                StreamType.BULK.defaultPriority(), 2L, 0L, 0x27, payload));
        for (int length = 0; length < valid.length; length++) {
            byte[] truncated = Arrays.copyOf(valid, length);
            try {
                FrameCodec.decode(truncated);
                throw new AssertionError("truncated bytes accepted at length " + length);
            } catch (FrameFormatException expected) {
                // expected
            }
        }
        Frame decoded = FrameCodec.decode(valid);
        assertEquals(StreamType.BULK, decoded.streamType());
    }

    @Test
    void everySingleByteMutationOfAValidFrameIsRejectedOrDecodesSafely() throws Exception {
        byte[] valid = FrameCodec.encode(new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK,
                StreamType.BULK.defaultPriority(), 2L, 0L, 0x27, new byte[]{1, 2, 3, 4}));
        int accepted = 0;
        int rejected = 0;
        for (int position = 0; position < valid.length; position++) {
            for (int value = 0; value < 256; value++) {
                if ((valid[position] & 0xFF) == value) {
                    continue;
                }
                byte[] mutated = valid.clone();
                mutated[position] = (byte) value;
                try {
                    Frame decoded = FrameCodec.decode(mutated);
                    assertTrue(decoded.sequence() >= Frame.SEQUENCE_START);
                    accepted++;
                } catch (FrameFormatException expected) {
                    rejected++;
                } catch (RuntimeException unexpected) {
                    throw new AssertionError("mutated byte at offset " + position + " value " + value
                            + " leaked unchecked exception", unexpected);
                }
            }
        }
        assertTrue(accepted > 0 && rejected > 0,
                "mutation matrix should exercise both accepted and rejected mutations: accepted=" + accepted
                        + " rejected=" + rejected);
    }

    @Test
    void partialFeedsOfAMaxLegalFrameNeverExceedConfiguredBufferingBound() throws Exception {
        ProtocolLimits limits = new ProtocolLimits(1024, 900, 64, 65536L, 16384L, 250L);
        Frame original = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK,
                StreamType.BULK.defaultPriority(), 7L, 0L, 0x27, new byte[800]);
        byte[] encoded = FrameCodec.encode(original, limits);
        assertTrue(encoded.length <= limits.maxFrameSize());
        FrameDecoder decoder = new FrameDecoder(limits);
        List<Frame> decoded = new java.util.ArrayList<>();
        for (int i = 0; i < encoded.length; i++) {
            decoded.addAll(decoder.feed(new byte[]{encoded[i]}));
            assertTrue(decoder.bufferedBytes() <= limits.maxFrameSize(),
                    "partial frame buffered " + decoder.bufferedBytes() + " > maxFrameSize after byte " + i);
        }
        assertEquals(1, decoded.size());
        assertEquals(7L, decoded.get(0).sequence());
        assertEquals(0, decoder.bufferedBytes());
    }
}
package top.lsfstudio.quic.stream;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FrameInputStreamTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;

    private static Frame frame(StreamType type, long seq, int packetId, byte[] payload) {
        return new Frame(FrameType.MINECRAFT_PACKET, 0, type, type.defaultPriority(), seq, 0, packetId, payload);
    }

    private static byte[] encode(Frame... frames) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Frame frame : frames) {
            out.write(FrameCodec.encode(frame, LIMITS));
        }
        return out.toByteArray();
    }

    @Test
    void readsSeveralFramesAcrossTinyReadsWithoutLosingAny() throws Exception {
        Frame a = frame(StreamType.CONTROL, 2, 1, new byte[]{1, 2, 3});
        Frame b = frame(StreamType.BULK, 2, 39, new byte[200]);
        Frame c = frame(StreamType.BULK, 3, 39, new byte[]{0x39});
        byte[] wire = encode(a, b, c);
        try (FrameInputStream reader = new FrameInputStream(new ChunkedInputStream(wire, 7), LIMITS)) {
            assertEquals(a, reader.readFrame());
            assertEquals(b, reader.readFrame());
            assertEquals(c, reader.readFrame());
            assertNull(reader.readFrame());
            assertNull(reader.readFrame());
        }
    }

    @Test
    void returnsFramesAfterEofWithNothingLeftAndThrowsOnTruncation() throws Exception {
        byte[] wire = encode(frame(StreamType.CONTROL, 2, 0, new byte[]{0}));
        try (FrameInputStream reader = new FrameInputStream(new ByteArrayInputStream(wire), LIMITS)) {
            assertEquals(2, reader.readRequired().sequence());
            assertNull(reader.readFrame());
            IOException eof = assertThrows(IOException.class, reader::readRequired);
            assertEquals(true, eof.getMessage().contains("Unexpected EOF"));
        }
        try (FrameInputStream truncated = new FrameInputStream(new ByteArrayInputStream(Arrays.copyOf(wire, wire.length - 1)), LIMITS)) {
            IOException e = assertThrows(IOException.class, truncated::readFrame);
            assertEquals(true, e.getMessage().contains("Truncated"), e.getMessage());
        }
    }

    @Test
    void wrapsMalformedWireAsIoException() throws Exception {
        byte[] wire = encode(frame(StreamType.CONTROL, 2, 0, new byte[]{0}));
        wire[0] = 0;
        try (FrameInputStream reader = new FrameInputStream(new ByteArrayInputStream(wire), LIMITS)) {
            IOException e = assertThrows(IOException.class, reader::readFrame);
            assertEquals(true, e.getMessage().contains("Malformed LSF frame"), e.getMessage());
        }
    }

    @Test
    void frameStreamsWritesEncodedFramesAndFlushIsHarmless() throws Exception {
        Frame frame = frame(StreamType.REALTIME, 2, 0x1A, new byte[]{0x1A, 0x42});
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameStreams.writeFrameAndFlush(out, frame, LIMITS);
        Frame decoded = FrameCodec.decode(out.toByteArray(), LIMITS);
        assertEquals(frame, decoded);
        assertArrayEquals(FrameCodec.encode(frame, LIMITS), out.toByteArray());
    }

    private static final class ChunkedInputStream extends InputStream {
        private final byte[] bytes;
        private final int chunk;
        private int offset;

        ChunkedInputStream(byte[] bytes, int chunk) {
            this.bytes = bytes;
            this.chunk = chunk;
        }

        @Override
        public int read() {
            if (offset >= bytes.length) {
                return -1;
            }
            return bytes[offset++] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (offset >= bytes.length) {
                return -1;
            }
            int count = Math.min(Math.min(chunk, len), bytes.length - offset);
            System.arraycopy(bytes, offset, b, off, count);
            offset += count;
            return count;
        }
    }
}
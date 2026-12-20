package top.lsfstudio.quic.stream;

import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameDecoder;
import top.lsfstudio.quic.protocol.v2.FrameFormatException;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Objects;

/**
 * Blocking reader for a byte stream of LSF v2 frames (one decoder per direction).
 * Unlike the Netty ByteToMessageDecoder adapter it keeps decoded-but-not-yet-consumed
 * frames, so a caller may read a handshake frame and later hand the same reader to
 * the data relay without losing bytes that were read ahead.
 */
public final class FrameInputStream implements AutoCloseable {
    private static final int CHUNK_BYTES = 8192;
    private final InputStream input;
    private final FrameDecoder decoder;
    private final ArrayDeque<Frame> queued = new ArrayDeque<>();
    private final byte[] chunk = new byte[CHUNK_BYTES];

    public FrameInputStream(InputStream input, ProtocolLimits limits) {
        this.input = Objects.requireNonNull(input, "input");
        this.decoder = new FrameDecoder(Objects.requireNonNull(limits, "limits"));
    }

    /** Returns the next complete frame, or null on a clean EOF at a frame boundary. */
    public Frame readFrame() throws IOException {
        while (queued.isEmpty()) {
            int read = input.read(chunk);
            if (read < 0) {
                if (decoder.hasBufferedData()) {
                    throw new IOException("Truncated LSF frame at end of stream (" + decoder.bufferedBytes() + " buffered bytes)");
                }
                return null;
            }
            if (read == 0) {
                continue;
            }
            try {
                queued.addAll(decoder.feed(Arrays.copyOf(chunk, read)));
            } catch (FrameFormatException e) {
                throw new IOException("Malformed LSF frame: " + e.getMessage(), e);
            }
        }
        return queued.removeFirst();
    }

    public Frame readRequired() throws IOException {
        Frame frame = readFrame();
        if (frame == null) {
            throw new IOException("Unexpected EOF while waiting for an LSF frame");
        }
        return frame;
    }

    @Override
    public void close() throws IOException {
        input.close();
    }
}

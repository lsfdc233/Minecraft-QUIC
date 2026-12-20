package top.lsfstudio.quic.stream;

import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameFormatException;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Objects;

/** Blocking Frame v2 writer for one logical stream/direction. */
public final class FrameStreams {
    private FrameStreams() {
    }

    public static void writeFrame(OutputStream output, Frame frame, ProtocolLimits limits) throws IOException {
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(limits, "limits");
        try {
            output.write(FrameCodec.encode(frame, limits));
        } catch (FrameFormatException e) {
            throw new IOException("Cannot encode LSF frame: " + e.getMessage(), e);
        }
    }

    public static void writeFrameAndFlush(OutputStream output, Frame frame, ProtocolLimits limits) throws IOException {
        writeFrame(output, frame, limits);
        output.flush();
    }
}

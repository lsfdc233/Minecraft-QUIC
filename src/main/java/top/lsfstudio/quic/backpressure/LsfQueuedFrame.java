package top.lsfstudio.quic.backpressure;

import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Objects;

/** A pre-encoded Frame sitting in a per-stream byte-bounded queue. */
public record LsfQueuedFrame(Frame frame, byte[] wireBytes, long enqueueNanos) {
    public LsfQueuedFrame {
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(wireBytes, "wireBytes");
        if (wireBytes.length == 0) {
            throw new IllegalArgumentException("wireBytes must not be empty");
        }
        wireBytes = wireBytes.clone();
    }

    @Override
    public byte[] wireBytes() {
        return wireBytes.clone();
    }

    public int wireSize() {
        return wireBytes.length;
    }

    public StreamType streamType() {
        return frame.streamType();
    }
}

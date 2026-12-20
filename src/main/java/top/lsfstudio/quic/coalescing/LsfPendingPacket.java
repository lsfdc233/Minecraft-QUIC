package top.lsfstudio.quic.coalescing;

import java.util.Objects;

/** One unsent, not-yet-sequenced local packet in LsfPacketCoalescer's staging model. */
public record LsfPendingPacket<T>(LsfPacketDescriptor descriptor, T payload, long enqueueNanos) {
    public LsfPendingPacket {
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(payload, "payload");
        if (enqueueNanos < 0) {
            throw new IllegalArgumentException("enqueueNanos must be non-negative: " + enqueueNanos);
        }
    }
}

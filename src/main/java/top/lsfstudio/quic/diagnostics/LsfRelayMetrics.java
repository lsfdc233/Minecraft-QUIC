package top.lsfstudio.quic.diagnostics;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.List;
import java.util.Objects;

/**
 * In-memory snapshot of the multi-stream relay attached to one connection. Byte counters count
 * encoded LSF frame wire bytes written to (tx) or delivered from (rx) the relay; queue/spill/
 * dependency values are gauges read at snapshot time.
 */
public record LsfRelayMetrics(
        boolean spillEnabled,
        long outboundFrames,
        long outboundBytes,
        long inboundFrames,
        long inboundBytes,
        long queuedBytes,
        long queuedFrames,
        long queueOldestAgeNanos,
        long mailboxFrames,
        long mailboxBytes,
        long scheduledFrames,
        long spillPendingBytes,
        long spillPendingFrames,
        long spillFileBytes,
        long spillMaxFileBytes,
        long spillAppendedFrames,
        long spillAppendedBytes,
        long spillDeliveredFrames,
        long spillDeliveredBytes,
        long spillCompactions,
        long spillTruncations,
        long dependencyPending,
        long dependencyFramesWithDependency,
        List<LsfStreamMetrics> streams
) {
    public LsfRelayMetrics {
        Objects.requireNonNull(streams, "streams");
        streams = List.copyOf(streams);
    }

    /** Empty relay view used for connections without an attached five-stream frame relay. */
    public static LsfRelayMetrics empty() {
        LsfStreamMetrics[] streams = new LsfStreamMetrics[StreamType.values().length];
        for (StreamType type : StreamType.values()) {
            streams[type.ordinal()] = LsfStreamMetrics.empty(type);
        }
        return new LsfRelayMetrics(false, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
                0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, List.of(streams));
    }

    /** Per-stream view; returns an empty entry when a hand-made snapshot omitted the stream. */
    public LsfStreamMetrics stream(StreamType type) {
        Objects.requireNonNull(type, "type");
        for (LsfStreamMetrics stream : streams) {
            if (stream.type() == type) {
                return stream;
            }
        }
        return LsfStreamMetrics.empty(type);
    }
}

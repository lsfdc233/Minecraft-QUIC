package top.lsfstudio.quic.diagnostics;

import top.lsfstudio.quic.connection.TransportMode;

import java.util.Objects;

/** Immutable point-in-time view of one tracked connection. */
public record LsfConnectionSnapshot(
        long id,
        LsfRole role,
        TransportMode mode,
        String state,
        String targetHost,
        int targetPort,
        long ageMillis,
        int reconnectOrdinal,
        LsfRelayMetrics relay,
        LsfQuicStats quic
) {
    public LsfConnectionSnapshot {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(targetHost, "targetHost");
        relay = relay == null ? LsfRelayMetrics.empty() : relay;
        quic = quic == null ? LsfQuicStats.unavailable() : quic;
    }

    /** Lifetime average outbound frame rate; 0 until at least one millisecond has elapsed. */
    public double averageOutboundFramesPerSecond() {
        if (ageMillis <= 0L) {
            return 0.0d;
        }
        return relay.outboundFrames() * 1000.0d / ageMillis;
    }
}

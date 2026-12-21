package top.lsfstudio.quic.diagnostics;

import top.lsfstudio.quic.connection.TransportMode;

import java.util.Objects;

/**
 * Immutable point-in-time view of one tracked connection.
 *
 * <p>{@code targetHost}/{@code targetPort} are the user-entered logical server endpoint for
 * {@link LsfRole#CLIENT} connections, but the local Minecraft backend endpoint for
 * {@link LsfRole#SERVER} connections (never the remote client address). {@code reconnectOrdinal}
 * is assigned by the client negotiator only and is meaningless for server rows; the formatter
 * prints {@code reconnect=n/a} for them.</p>
 */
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

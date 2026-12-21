package top.lsfstudio.quic.diagnostics;

import tech.kwik.core.QuicConnection;
import tech.kwik.core.Statistics;

import java.util.Objects;

/**
 * Cheap sampler for QUIC-level counters. Implementations must not perform IO or block. Called only
 * when an administrator asks for a diagnostics snapshot, never from the packet hot path.
 */
@FunctionalInterface
public interface LsfQuicStatsSource {
    LsfQuicStats sample();

    /** Wraps Kwik's send-side statistics; any sampling failure degrades to {@link LsfQuicStats#unavailable()}. */
    static LsfQuicStatsSource of(QuicConnection connection) {
        Objects.requireNonNull(connection, "connection");
        return () -> {
            try {
                Statistics stats = connection.getStats();
                if (stats == null) {
                    return LsfQuicStats.unavailable();
                }
                return new LsfQuicStats(true, stats.smoothedRtt(), stats.rttVar(), stats.latestRtt(),
                        stats.lostPackets(), stats.packetsSent(), stats.datagramsSent(),
                        stats.bytesSent(), stats.dataBytesSent(), stats.efficiency());
            } catch (RuntimeException closedOrUnsupported) {
                return LsfQuicStats.unavailable();
            }
        };
    }
}

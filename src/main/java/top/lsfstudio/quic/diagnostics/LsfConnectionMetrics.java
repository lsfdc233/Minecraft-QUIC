package top.lsfstudio.quic.diagnostics;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Mutable diagnostics handle for exactly one negotiated connection. It holds no packet data and
 * never writes to disk or logs on the hot path: the relay only updates its in-memory sampler,
 * and counters are read by value when {@link LsfDiagnosticsManager#snapshot()} is called.
 */
public final class LsfConnectionMetrics {
    private final long connectionId;
    private final long createdAtMillis;
    private final AtomicReference<LsfRelayMetricsSource> relay = new AtomicReference<>();
    private final AtomicReference<LsfQuicStatsSource> quicStats = new AtomicReference<>();
    private final AtomicInteger reconnectOrdinal = new AtomicInteger(1);

    LsfConnectionMetrics(long connectionId) {
        this.connectionId = connectionId;
        this.createdAtMillis = System.currentTimeMillis();
    }

    public long connectionId() {
        return connectionId;
    }

    public long createdAtMillis() {
        return createdAtMillis;
    }

    /** Attaches the current relay view; later snapshots read gauges directly from the relay. */
    public void attachRelay(LsfRelayMetricsSource source) {
        relay.set(Objects.requireNonNull(source, "source"));
    }

    /** Attaches the QUIC-level statistics sampler (client or server Kwik connection). */
    public void attachQuicStats(LsfQuicStatsSource source) {
        quicStats.set(Objects.requireNonNull(source, "source"));
    }

    /** 1 for the first established session for a logical endpoint, 2 for the first reconnect, etc. */
    public void setReconnectOrdinal(int ordinal) {
        if (ordinal < 1) {
            throw new IllegalArgumentException("reconnect ordinal must be >= 1, got " + ordinal);
        }
        reconnectOrdinal.set(ordinal);
    }

    public int reconnectOrdinal() {
        return reconnectOrdinal.get();
    }

    LsfRelayMetrics sampleRelay() {
        LsfRelayMetricsSource source = relay.get();
        if (source == null) {
            return LsfRelayMetrics.empty();
        }
        try {
            LsfRelayMetrics sampled = source.sample();
            return sampled == null ? LsfRelayMetrics.empty() : sampled;
        } catch (RuntimeException diagnosticFailure) {
            // A diagnostics query must never take down the connection or the admin caller.
            return LsfRelayMetrics.empty();
        }
    }

    LsfQuicStats sampleQuic() {
        LsfQuicStatsSource source = quicStats.get();
        if (source == null) {
            return LsfQuicStats.unavailable();
        }
        try {
            LsfQuicStats sampled = source.sample();
            return sampled == null ? LsfQuicStats.unavailable() : sampled;
        } catch (RuntimeException diagnosticFailure) {
            return LsfQuicStats.unavailable();
        }
    }
}

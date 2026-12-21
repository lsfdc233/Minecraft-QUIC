package top.lsfstudio.quic.diagnostics;

/**
 * Point-in-time QUIC send-side statistics sampled from Kwik's {@code QuicConnection.getStats()}.
 * RTT values are integer milliseconds as produced by Kwik's RttEstimator. Kwik 0.12.5 does not
 * expose a congestion-controller state or received-byte counters here; those fields are deliberately
 * absent rather than guessed (the formatter prints {@code congestion: n/a}).
 */
public record LsfQuicStats(
        boolean available,
        int smoothedRttMillis,
        int rttVarianceMillis,
        int latestRttMillis,
        long lostPackets,
        long packetsSent,
        int datagramsSent,
        long bytesSent,
        long dataBytesSent,
        double efficiencyPercent
) {
    public static LsfQuicStats unavailable() {
        return new LsfQuicStats(false, 0, 0, 0, 0L, 0L, 0, 0L, 0L, 0.0d);
    }

    /** Lost packets per thousand sent packets; 0 when no sample is available. */
    public long lossRatePerMille() {
        if (!available || packetsSent <= 0L) {
            return 0L;
        }
        return lostPackets * 1000L / packetsSent;
    }
}

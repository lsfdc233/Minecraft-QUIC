package top.lsfstudio.quic.diagnostics;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable aggregate snapshot returned by {@link LsfDiagnosticsManager#snapshot()}. */
public record LsfTransportMetrics(
        long capturedAtMillis,
        LsfServiceStatus service,
        long totalConnectionsCreated,
        long totalConnectionsClosed,
        long fallbackCount,
        Map<LsfFallbackReason, Long> fallbacksByReason,
        long reconnectCount,
        List<LsfConnectionSnapshot> connections,
        List<LsfFailureRecord> recentFailures
) {
    public LsfTransportMetrics {
        Objects.requireNonNull(service, "service");
        EnumMap<LsfFallbackReason, Long> fallbacks = new EnumMap<>(LsfFallbackReason.class);
        if (fallbacksByReason != null) {
            fallbacks.putAll(fallbacksByReason);
        }
        fallbacksByReason = Collections.unmodifiableMap(fallbacks);
        connections = List.copyOf(Objects.requireNonNull(connections, "connections"));
        recentFailures = List.copyOf(Objects.requireNonNull(recentFailures, "recentFailures"));
    }

    public int activeConnections() {
        return connections.size();
    }

    public long totalQueuedBytes() {
        long total = 0L;
        for (LsfConnectionSnapshot c : connections) {
            total = Math.addExact(total, c.relay().queuedBytes());
        }
        return total;
    }

    public long totalQueuedFrames() {
        long total = 0L;
        for (LsfConnectionSnapshot c : connections) {
            total += c.relay().queuedFrames();
        }
        return total;
    }

    public long totalMailboxFrames() {
        long total = 0L;
        for (LsfConnectionSnapshot c : connections) {
            total += c.relay().mailboxFrames();
        }
        return total;
    }

    public long totalMailboxBytes() {
        long total = 0L;
        for (LsfConnectionSnapshot c : connections) {
            total += c.relay().mailboxBytes();
        }
        return total;
    }

    public long totalSpillPendingBytes() {
        long total = 0L;
        for (LsfConnectionSnapshot c : connections) {
            total += c.relay().spillPendingBytes();
        }
        return total;
    }

    public long totalSpillPendingFrames() {
        long total = 0L;
        for (LsfConnectionSnapshot c : connections) {
            total += c.relay().spillPendingFrames();
        }
        return total;
    }

    public long totalSpillFileBytes() {
        long total = 0L;
        for (LsfConnectionSnapshot c : connections) {
            total += c.relay().spillFileBytes();
        }
        return total;
    }

    public long totalDependencyPending() {
        long total = 0L;
        for (LsfConnectionSnapshot c : connections) {
            total += c.relay().dependencyPending();
        }
        return total;
    }

    public long totalScheduledFrames() {
        long total = 0L;
        for (LsfConnectionSnapshot c : connections) {
            total += c.relay().scheduledFrames();
        }
        return total;
    }

    public long totalFramesSent() {
        long total = 0L;
        for (LsfConnectionSnapshot c : connections) {
            total += c.relay().outboundFrames();
        }
        return total;
    }

    public long totalBytesSent() {
        long total = 0L;
        for (LsfConnectionSnapshot c : connections) {
            total += c.relay().outboundBytes();
        }
        return total;
    }

    public long totalFramesReceived() {
        long total = 0L;
        for (LsfConnectionSnapshot c : connections) {
            total += c.relay().inboundFrames();
        }
        return total;
    }

    public long totalBytesReceived() {
        long total = 0L;
        for (LsfConnectionSnapshot c : connections) {
            total += c.relay().inboundBytes();
        }
        return total;
    }
}

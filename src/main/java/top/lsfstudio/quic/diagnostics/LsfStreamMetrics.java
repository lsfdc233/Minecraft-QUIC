package top.lsfstudio.quic.diagnostics;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Objects;

/**
 * Relay gauges for one logical stream, sampled on demand from the in-memory relay state.
 * Counters other than the outbound/inbound wire counters are point-in-time gauges.
 * {@link #state()} is a derived diagnostic label (not a protocol state machine).
 */
public record LsfStreamMetrics(
        StreamType type,
        long queuedBytes,
        long queuedFrames,
        long queueOldestAgeNanos,
        long mailboxFrames,
        long mailboxBytes,
        boolean flowBlocked,
        long schedulerDeficitBytes,
        long scheduledFrames,
        long spillPendingBytes,
        long spillPendingFrames,
        long dependencyPending,
        long outboundFrames,
        long outboundBytes,
        long inboundFrames,
        long inboundBytes
) {
    public LsfStreamMetrics {
        Objects.requireNonNull(type, "type");
    }

    public static LsfStreamMetrics empty(StreamType type) {
        return new LsfStreamMetrics(type, 0L, 0L, 0L, 0L, 0L, false, 0L, 0L,
                0L, 0L, 0L, 0L, 0L, 0L, 0L);
    }

    /** Derived label: FLOW_BLOCKED, QUEUED, WRITING, SPILLED, WAITING_DEPENDENCY or IDLE. */
    public String state() {
        if (flowBlocked) {
            return "FLOW_BLOCKED";
        }
        if (queuedFrames > 0L) {
            return "QUEUED";
        }
        if (mailboxFrames > 0L) {
            return "WRITING";
        }
        if (spillPendingFrames > 0L) {
            return "SPILLED";
        }
        if (dependencyPending > 0L) {
            return "WAITING_DEPENDENCY";
        }
        return "IDLE";
    }
}

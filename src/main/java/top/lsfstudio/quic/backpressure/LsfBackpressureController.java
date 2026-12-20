package top.lsfstudio.quic.backpressure;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Objects;

/**
 * Soft-watermark admission policy for local frames before they enter LsfQueueManager.
 * ACCEPT: enqueue allowed. DELAY: stop reading/producing more of this (or all) input until
 * the queue drains or connection becomes writable again; do not discard the frame. REJECT:
 * the frame cannot fit the hard byte limits; the caller must treat this as a session-level
 * backpressure failure and close rather than silently dropping game data.
 */
public final class LsfBackpressureController {
    public enum Decision { ACCEPT, DELAY, REJECT }

    public static final double DEFAULT_HIGH_WATERMARK_RATIO = 0.75;

    private final LsfQueueManager queues;
    private final double highWatermarkRatio;
    private volatile boolean connectionWritable = true;

    public LsfBackpressureController(LsfQueueManager queues) {
        this(queues, DEFAULT_HIGH_WATERMARK_RATIO);
    }

    public LsfBackpressureController(LsfQueueManager queues, double highWatermarkRatio) {
        this.queues = Objects.requireNonNull(queues, "queues");
        if (!(highWatermarkRatio > 0.0 && highWatermarkRatio < 1.0)) {
            throw new IllegalArgumentException("highWatermarkRatio must be in (0,1): " + highWatermarkRatio);
        }
        this.highWatermarkRatio = highWatermarkRatio;
    }

    public LsfQueueManager queues() {
        return queues;
    }

    public double highWatermarkRatio() {
        return highWatermarkRatio;
    }

    public void setConnectionWritable(boolean writable) {
        this.connectionWritable = writable;
    }

    public boolean isConnectionWritable() {
        return connectionWritable;
    }

    public long highWatermarkBytes(long limitBytes) {
        // Never let tiny test/custom limits collapse the watermark to 0 (which would DELAY forever).
        return Math.max(1L, (long) Math.floor(limitBytes * highWatermarkRatio));
    }

    public long perStreamHighWatermarkBytes() {
        return highWatermarkBytes(queues.perStreamLimitBytes());
    }

    public long totalHighWatermarkBytes() {
        return highWatermarkBytes(queues.totalLimitBytes());
    }

    /** Pure admission check for one frame of {@code frameBytes} encoded bytes on a stream. */
    public Decision evaluate(StreamType type, int frameBytes) {
        Objects.requireNonNull(type, "type");
        if (frameBytes <= 0) {
            throw new IllegalArgumentException("frameBytes must be positive: " + frameBytes);
        }
        if (frameBytes > queues.perStreamLimitBytes()) {
            return Decision.REJECT;
        }
        long streamQueued = queues.queuedBytes(type);
        if (streamQueued + frameBytes > queues.perStreamLimitBytes()) {
            return Decision.REJECT;
        }
        long totalQueued = queues.totalQueuedBytes();
        if (totalQueued + frameBytes > queues.totalLimitBytes()) {
            return Decision.REJECT;
        }
        if (!connectionWritable) {
            return Decision.DELAY;
        }
        if (streamQueued >= perStreamHighWatermarkBytes() || totalQueued >= totalHighWatermarkBytes()) {
            return Decision.DELAY;
        }
        return Decision.ACCEPT;
    }
}
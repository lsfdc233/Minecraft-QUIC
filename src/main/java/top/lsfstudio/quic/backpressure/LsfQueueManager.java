package top.lsfstudio.quic.backpressure;

import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameFormatException;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * Byte-bounded per-stream outbound queues for Phase 3. Frames are encoded once on offer;
 * limits are enforced on encoded wire bytes (not frame counts). This class owns no threads
 * and performs no IO: the caller supplies frames and drains the selected stream's head.
 */
public final class LsfQueueManager {
    public static final long DEFAULT_PER_STREAM_LIMIT_BYTES = 4L * 1024L * 1024L;
    public static final long DEFAULT_TOTAL_LIMIT_BYTES = 16L * 1024L * 1024L;

    public enum OfferResult {
        ACCEPTED,
        REJECTED_FRAME_TOO_LARGE,
        REJECTED_STREAM_LIMIT,
        REJECTED_TOTAL_LIMIT
    }

    private final ProtocolLimits limits;
    private final long perStreamLimitBytes;
    private final long totalLimitBytes;
    private final EnumMap<StreamType, ArrayDeque<LsfQueuedFrame>> queues = new EnumMap<>(StreamType.class);
    private final EnumMap<StreamType, Long> queuedBytes = new EnumMap<>(StreamType.class);
    private long totalQueuedBytes;
    private long totalQueuedFrames;

    public LsfQueueManager(ProtocolLimits limits, long perStreamLimitBytes, long totalLimitBytes) {
        this.limits = Objects.requireNonNull(limits, "limits");
        if (perStreamLimitBytes <= 0) {
            throw new IllegalArgumentException("perStreamLimitBytes must be positive: " + perStreamLimitBytes);
        }
        if (totalLimitBytes < perStreamLimitBytes) {
            throw new IllegalArgumentException("totalLimitBytes must be >= perStreamLimitBytes");
        }
        this.perStreamLimitBytes = perStreamLimitBytes;
        this.totalLimitBytes = totalLimitBytes;
        for (StreamType type : StreamType.values()) {
            queues.put(type, new ArrayDeque<>());
            queuedBytes.put(type, 0L);
        }
    }

    public static LsfQueueManager initial(ProtocolLimits limits) {
        return new LsfQueueManager(limits, DEFAULT_PER_STREAM_LIMIT_BYTES, DEFAULT_TOTAL_LIMIT_BYTES);
    }

    public ProtocolLimits limits() {
        return limits;
    }

    public long perStreamLimitBytes() {
        return perStreamLimitBytes;
    }

    public long totalLimitBytes() {
        return totalLimitBytes;
    }

    /**
     * Encodes and queues a frame if the per-stream and total byte limits allow it.
     * Rejections never mutate queue state (the caller must not silently drop a required
     * game-semantic frame; it should apply upstream backpressure or close the session).
     */
    public synchronized OfferResult offer(Frame frame) {
        Objects.requireNonNull(frame, "frame");
        byte[] encoded;
        try {
            encoded = FrameCodec.encode(frame, limits);
        } catch (FrameFormatException e) {
            throw new IllegalArgumentException("Frame cannot be encoded: " + e.getMessage(), e);
        }
        return offerEncoded(frame, encoded, System.nanoTime());
    }

    /**
     * Adds an already-encoded frame with its original enqueue timestamp. The relay uses this
     * after a pre-admission check and to refill spill records without re-encoding or losing
     * queue age. Limit checks and state mutation are identical to {@link #offer(Frame)}.
     */
    public synchronized OfferResult offerEncoded(Frame frame, byte[] encoded, long enqueueNanos) {
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(encoded, "encoded");
        long wireSize = encoded.length;
        if (wireSize == 0) {
            throw new IllegalArgumentException("encoded frame must not be empty");
        }
        if (wireSize > perStreamLimitBytes) {
            return OfferResult.REJECTED_FRAME_TOO_LARGE;
        }
        StreamType type = frame.streamType();
        long streamAfter = queuedBytes.get(type) + wireSize;
        if (streamAfter > perStreamLimitBytes) {
            return OfferResult.REJECTED_STREAM_LIMIT;
        }
        long totalAfter = totalQueuedBytes + wireSize;
        if (totalAfter > totalLimitBytes) {
            return OfferResult.REJECTED_TOTAL_LIMIT;
        }
        queues.get(type).addLast(new LsfQueuedFrame(frame, encoded, enqueueNanos));
        queuedBytes.put(type, streamAfter);
        totalQueuedBytes = totalAfter;
        totalQueuedFrames++;
        return OfferResult.ACCEPTED;
    }

    public synchronized LsfQueuedFrame peekEntry(StreamType type) {
        return queues.get(type).peekFirst();
    }

    public synchronized Frame peek(StreamType type) {
        LsfQueuedFrame entry = queues.get(type).peekFirst();
        return entry == null ? null : entry.frame();
    }

    public synchronized LsfQueuedFrame pollEntry(StreamType type) {
        LsfQueuedFrame entry = queues.get(type).pollFirst();
        if (entry == null) {
            return null;
        }
        queuedBytes.put(type, queuedBytes.get(type) - entry.wireSize());
        totalQueuedBytes -= entry.wireSize();
        totalQueuedFrames--;
        return entry;
    }

    public synchronized Frame poll(StreamType type) {
        LsfQueuedFrame entry = pollEntry(type);
        return entry == null ? null : entry.frame();
    }

    public synchronized int headSize(StreamType type) {
        LsfQueuedFrame entry = queues.get(type).peekFirst();
        return entry == null ? 0 : entry.wireSize();
    }

    /** Non-empty streams only; suitable as LsfScheduler.next input. */
    public synchronized Map<StreamType, Integer> headSizes() {
        EnumMap<StreamType, Integer> heads = new EnumMap<>(StreamType.class);
        for (StreamType type : StreamType.values()) {
            LsfQueuedFrame entry = queues.get(type).peekFirst();
            if (entry != null) {
                heads.put(type, entry.wireSize());
            }
        }
        return Collections.unmodifiableMap(heads);
    }

    public synchronized long queuedBytes(StreamType type) {
        return queuedBytes.get(Objects.requireNonNull(type, "type"));
    }

    public synchronized long totalQueuedBytes() {
        return totalQueuedBytes;
    }

    public synchronized int queuedFrames(StreamType type) {
        return queues.get(type).size();
    }

    public synchronized long totalQueuedFrames() {
        return totalQueuedFrames;
    }

    public synchronized boolean isEmpty() {
        return totalQueuedFrames == 0;
    }

    /** Age of the oldest queued frame in nanoseconds, or 0 when the stream queue is empty. */
    public synchronized long oldestAgeNanos(StreamType type, long nowNanos) {
        LsfQueuedFrame entry = queues.get(type).peekFirst();
        return entry == null ? 0L : Math.max(0L, nowNanos - entry.enqueueNanos());
    }

    public synchronized void clearStream(StreamType type) {
        ArrayDeque<LsfQueuedFrame> queue = queues.get(type);
        long bytes = queuedBytes.get(type);
        totalQueuedFrames -= queue.size();
        totalQueuedBytes -= bytes;
        queue.clear();
        queuedBytes.put(type, 0L);
    }

    public synchronized void clear() {
        for (StreamType type : StreamType.values()) {
            queues.get(type).clear();
            queuedBytes.put(type, 0L);
        }
        totalQueuedFrames = 0;
        totalQueuedBytes = 0;
    }
}

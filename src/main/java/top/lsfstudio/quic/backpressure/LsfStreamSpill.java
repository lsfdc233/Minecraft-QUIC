package top.lsfstudio.quic.backpressure;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.io.EOFException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Objects;

/**
 * Session-scoped, byte-bounded per-stream spill files for the Phase 4 P1 spill valve.
 *
 * <p>A record is {@code [int wireLength][wire bytes][long enqueueNanos]} in append order.
 * This is a temporary handoff, not a recovery log: every file is plaintext, lives below one
 * private session directory and is deleted by {@link #close()} (best effort).
 *
 * <p>All methods are synchronized internally. The relay additionally calls them while holding
 * its own admission lock so polling the last record and appending it to the memory queue cannot
 * interleave with the upload reader admitting a newer frame of the same stream.</p>
 */
public final class LsfStreamSpill implements AutoCloseable {
    /** Result of an append attempt. A quota result means "do not append; wait or fall back". */
    public enum AppendResult {
        APPENDED,
        PER_STREAM_QUOTA,
        TOTAL_QUOTA
    }

    /** One decoded spill record; wire bytes are the exact pre-encoded Frame bytes. */
    public record Record(byte[] wireBytes, long enqueueNanos) {
        public Record {
            Objects.requireNonNull(wireBytes, "wireBytes");
        }
    }

    /** Immutable point-in-time spill counters for acceptance/diagnostic observers. */
    public record Stats(long appendedFrames, long appendedBytes, long deliveredFrames, long deliveredBytes,
                        long pendingBytes, long pendingFrames, long totalFileBytes, long maxFileBytes,
                        long compactions, long truncations) {
    }

    private static final int LENGTH_BYTES = Integer.BYTES;
    private static final int TIMESTAMP_BYTES = Long.BYTES;

    private static final class Lane {
        RandomAccessFile file;
        Path path;
        long readOffset;
        long writeOffset;
        long pendingBytes;
        long pendingFrames;
    }

    private final LsfSpillPolicy policy;
    private final int maxFrameSize;
    private final Path sessionDirectory;
    private final EnumMap<StreamType, Lane> lanes = new EnumMap<>(StreamType.class);
    private long totalPendingBytes;
    private long appendedFrames;
    private long appendedBytes;
    private long deliveredFrames;
    private long deliveredBytes;
    private long compactions;
    private long truncations;
    private long cleanupFailures;
    private boolean cleanupComplete;
    private boolean closed;

    private LsfStreamSpill(LsfSpillPolicy policy, int maxFrameSize, Path sessionDirectory) {
        this.policy = policy;
        this.maxFrameSize = maxFrameSize;
        this.sessionDirectory = sessionDirectory;
        for (StreamType type : StreamType.values()) {
            lanes.put(type, new Lane());
        }
    }

    /**
     * Creates a unique session directory below {@code policy.directory()} (creating the base
     * directory when missing). Files are opened lazily on the first spill of each stream.
     */
    public static LsfStreamSpill open(LsfSpillPolicy policy, int maxFrameSize) throws IOException {
        Objects.requireNonNull(policy, "policy");
        if (!policy.enabled()) {
            throw new IllegalArgumentException("spill policy is disabled");
        }
        if (maxFrameSize <= 0) {
            throw new IllegalArgumentException("maxFrameSize must be positive: " + maxFrameSize);
        }
        Files.createDirectories(policy.directory());
        Path sessionDirectory = Files.createTempDirectory(policy.directory(), "lsf-quic-spool-");
        return new LsfStreamSpill(policy, maxFrameSize, sessionDirectory);
    }

    public static long recordSize(int wireLength) {
        return (long) LENGTH_BYTES + wireLength + (long) TIMESTAMP_BYTES;
    }

    public LsfSpillPolicy policy() {
        return policy;
    }

    public Path sessionDirectory() {
        return sessionDirectory;
    }

    public synchronized boolean hasPending(StreamType type) {
        return lane(type).pendingFrames > 0L;
    }

    public synchronized boolean hasPendingAny() {
        return totalPendingBytes > 0L;
    }

    public synchronized long pendingBytes(StreamType type) {
        return lane(type).pendingBytes;
    }

    public synchronized long pendingFrames(StreamType type) {
        return lane(type).pendingFrames;
    }

    public synchronized long totalPendingBytes() {
        return totalPendingBytes;
    }

    public synchronized long appendedFrames() {
        return appendedFrames;
    }

    public synchronized long appendedBytes() {
        return appendedBytes;
    }

    public synchronized long deliveredFrames() {
        return deliveredFrames;
    }

    public synchronized long deliveredBytes() {
        return deliveredBytes;
    }

    /** Actual logical spill-file bytes (sum of lane write offsets; equals Files.size) across lanes. */
    public synchronized long totalFileBytes() {
        return totalFileBytesLocked();
    }

    /** Largest current lane file size, bounded by the per-stream quota. */
    public synchronized long maxFileBytes() {
        long max = 0L;
        for (Lane lane : lanes.values()) {
            if (lane.file != null && lane.writeOffset > max) {
                max = lane.writeOffset;
            }
        }
        return max;
    }

    public synchronized Stats stats() {
        long frames = 0L;
        for (Lane lane : lanes.values()) {
            frames += lane.pendingFrames;
        }
        return new Stats(appendedFrames, appendedBytes, deliveredFrames, deliveredBytes,
                totalPendingBytes, frames, totalFileBytesLocked(), maxCurrentFileBytesLocked(),
                compactions, truncations);
    }

    private long totalFileBytesLocked() {
        long total = 0L;
        for (Lane lane : lanes.values()) {
            if (lane.file != null) {
                total += lane.writeOffset;
            }
        }
        return total;
    }

    private long maxCurrentFileBytesLocked() {
        long max = 0L;
        for (Lane lane : lanes.values()) {
            if (lane.file != null && lane.writeOffset > max) {
                max = lane.writeOffset;
            }
        }
        return max;
    }

    /**
     * Appends one pre-encoded frame to the stream's spill file if both quotas allow it.
     * Returns a quota result without touching the file when the record would exceed a quota.
     * Throws IOException on file-system failure (the caller must fail the session closed).
     */
    public synchronized AppendResult tryAppend(StreamType type, byte[] wireBytes, long enqueueNanos)
            throws IOException {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(wireBytes, "wireBytes");
        if (wireBytes.length == 0 || wireBytes.length > maxFrameSize) {
            throw new IllegalArgumentException("wireBytes length out of range: " + wireBytes.length);
        }
        ensureOpen();
        long recordSize = recordSize(wireBytes.length);
        Lane lane = lane(type);
        if (lane.pendingBytes + recordSize > policy.perStreamBytes()) {
            return AppendResult.PER_STREAM_QUOTA;
        }
        if (totalPendingBytes + recordSize > policy.totalBytes()) {
            return AppendResult.TOTAL_QUOTA;
        }
        // File bytes include the consumed prefix. Compact before an append would make a lane
        // file (or the sum of all lane files) exceed the same quotas. Without this, a sustained
        // spill/refill workload that never fully drains a lane would grow disk without bound
        // (the pending-byte quota alone is not enough).
        if (lane.file != null && lane.readOffset > 0L
                && lane.writeOffset + recordSize > policy.perStreamBytes()) {
            compactLane(lane);
        }
        if (totalFileBytesLocked() + recordSize > policy.totalBytes()) {
            for (Lane other : lanes.values()) {
                if (other.file != null && other.readOffset > 0L) {
                    compactLane(other);
                }
            }
        }
        if (lane.file != null && lane.writeOffset + recordSize > policy.perStreamBytes()) {
            throw new IOException("spill file would exceed per-stream quota for " + type);
        }
        if (totalFileBytesLocked() + recordSize > policy.totalBytes()) {
            throw new IOException("spill files would exceed total quota");
        }
        if (lane.file == null) {
            Path created = Files.createTempFile(sessionDirectory,
                    "stream-" + type.name().toLowerCase(Locale.ROOT) + "-", ".spill");
            try {
                lane.file = new RandomAccessFile(created.toFile(), "rw");
                lane.path = created;
            } catch (IOException | RuntimeException openFailure) {
                try {
                    Files.deleteIfExists(created);
                } catch (IOException ignored) {
                }
                throw openFailure;
            }
        }
        lane.file.seek(lane.writeOffset);
        lane.file.writeInt(wireBytes.length);
        lane.file.write(wireBytes);
        lane.file.writeLong(enqueueNanos);
        lane.writeOffset += recordSize;
        lane.pendingBytes += recordSize;
        lane.pendingFrames++;
        totalPendingBytes += recordSize;
        appendedFrames++;
        appendedBytes += recordSize;
        return AppendResult.APPENDED;
    }

    /**
     * Returns the wire length of the next FIFO record for this stream, or {@code -1} when none
     * is pending. Validates the record header so corrupt/truncated spool state fails closed.
     */
    public synchronized int peekNextWireLength(StreamType type) throws IOException {
        ensureOpen();
        Lane lane = lane(type);
        if (lane.pendingFrames == 0L) {
            return -1;
        }
        if (lane.file == null) {
            throw new IOException("spill lane " + type + " has pending records without a file");
        }
        lane.file.seek(lane.readOffset);
        int wireLength;
        try {
            wireLength = lane.file.readInt();
        } catch (EOFException e) {
            throw new IOException("truncated spill record header for " + type, e);
        }
        validateHeader(type, lane, wireLength);
        return wireLength;
    }

    /**
     * Reads and removes the oldest FIFO record for this stream, decrementing its pending bytes.
     * The caller must append the returned record to the in-memory queue before releasing its
     * admission lock (the relay does so), otherwise a newer upload frame could overtake it.
     * Returns {@code null} when no record is pending.
     */
    public synchronized Record poll(StreamType type) throws IOException {
        ensureOpen();
        Lane lane = lane(type);
        if (lane.pendingFrames == 0L) {
            return null;
        }
        if (lane.file == null) {
            throw new IOException("spill lane " + type + " has pending records without a file");
        }
        lane.file.seek(lane.readOffset);
        int wireLength;
        try {
            wireLength = lane.file.readInt();
        } catch (EOFException e) {
            throw new IOException("truncated spill record header for " + type, e);
        }
        validateHeader(type, lane, wireLength);
        byte[] wireBytes = new byte[wireLength];
        long enqueueNanos;
        try {
            lane.file.readFully(wireBytes);
            enqueueNanos = lane.file.readLong();
        } catch (EOFException e) {
            throw new IOException("truncated spill record body for " + type, e);
        }
        long recordSize = recordSize(wireLength);
        lane.readOffset += recordSize;
        lane.pendingBytes -= recordSize;
        lane.pendingFrames--;
        totalPendingBytes -= recordSize;
        deliveredFrames++;
        deliveredBytes += recordSize;
        if (lane.pendingFrames == 0L) {
            // Drained lanes must not keep byte offsets growing forever across spill/refill churn.
            // Truncate now so disk usage is bounded by the current pending quota, not session lifetime.
            lane.file.setLength(0L);
            lane.readOffset = 0L;
            lane.writeOffset = 0L;
            truncations++;
        }
        return new Record(wireBytes, enqueueNanos);
    }

    /**
     * Moves the unread tail [readOffset, writeOffset) to the start of the lane file and truncates
     * the consumed prefix. All file bytes include the consumed prefix, so doing this only when a
     * lane drains would not bound sustained churn. Caller holds the spill monitor.
     */
    private void compactLane(Lane lane) throws IOException {
        if (lane.file == null || lane.readOffset == 0L) {
            return;
        }
        long remaining = lane.writeOffset - lane.readOffset;
        if (remaining == 0L) {
            lane.file.setLength(0L);
            lane.readOffset = 0L;
            lane.writeOffset = 0L;
            compactions++;
            return;
        }
        byte[] buffer = new byte[(int) Math.min(64L * 1024L, remaining)];
        long src = lane.readOffset;
        long dst = 0L;
        long left = remaining;
        while (left > 0L) {
            int chunk = (int) Math.min(buffer.length, left);
            lane.file.seek(src);
            lane.file.readFully(buffer, 0, chunk);
            lane.file.seek(dst);
            lane.file.write(buffer, 0, chunk);
            src += chunk;
            dst += chunk;
            left -= chunk;
        }
        lane.file.setLength(remaining);
        lane.readOffset = 0L;
        lane.writeOffset = remaining;
        compactions++;
    }

    private void validateHeader(StreamType type, Lane lane, int wireLength) throws IOException {
        if (wireLength <= 0 || wireLength > maxFrameSize) {
            throw new IOException("corrupt spill record length " + wireLength + " for " + type);
        }
        long requiredEnd = lane.readOffset + recordSize(wireLength);
        if (requiredEnd > lane.writeOffset || requiredEnd > lane.file.length()) {
            throw new IOException("truncated spill record for " + type + " at offset " + lane.readOffset);
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("spill is closed");
        }
    }

    private Lane lane(StreamType type) {
        Lane lane = lanes.get(Objects.requireNonNull(type, "type"));
        if (lane == null) {
            throw new IllegalArgumentException("unknown stream type: " + type);
        }
        return lane;
    }

    /** Number of delete attempts that failed (for example a transient Windows open-handle lock). */
    public synchronized long cleanupFailures() {
        return cleanupFailures;
    }

    /** True once all lane paths and the session directory are gone. */
    public synchronized boolean cleanupComplete() {
        return cleanupComplete;
    }

    /**
     * Closes all open lane files and best-effort deletes the temporary files and session
     * directory. Idempotent and may be called again to retry a failed delete (useful on
     * Windows when another handle temporarily prevents deletion). Never throws.
     */
    @Override
    public synchronized void close() {
        closed = true;
        for (Lane lane : lanes.values()) {
            if (lane.file != null) {
                try {
                    lane.file.close();
                } catch (IOException ignored) {
                }
                lane.file = null;
            }
        }
        if (cleanupComplete) {
            return;
        }
        for (Lane lane : lanes.values()) {
            if (lane.path != null) {
                try {
                    Files.deleteIfExists(lane.path);
                    lane.path = null;
                } catch (IOException failure) {
                    cleanupFailures++;
                }
            }
        }
        try {
            Files.deleteIfExists(sessionDirectory);
        } catch (IOException failure) {
            cleanupFailures++;
        }
        cleanupComplete = !Files.exists(sessionDirectory);
    }
}
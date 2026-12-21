package top.lsfstudio.quic.backpressure;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Phase 4 P1 spill-valve policy. Disabled by default: with {@link #disabled()} the relay
 * keeps the pre-spill behaviour (pause the single upload reader at the memory high-watermark).
 * When enabled, frames that would cross a memory watermark are appended to a session-local,
 * byte-bounded per-stream temporary file and refilled in FIFO order. See
 * docs/research/phase4-nonblocking-design.md.
 */
public record LsfSpillPolicy(boolean enabled, Path directory, long perStreamBytes, long totalBytes) {
    public static final long DEFAULT_PER_STREAM_BYTES = 8L * 1024L * 1024L;
    public static final long DEFAULT_TOTAL_BYTES = 16L * 1024L * 1024L;

    public LsfSpillPolicy {
        if (enabled) {
            Objects.requireNonNull(directory, "directory");
            if (directory.toString().isBlank()) {
                throw new IllegalArgumentException("spill directory must not be blank");
            }
            if (perStreamBytes <= 0) {
                throw new IllegalArgumentException("perStreamBytes must be positive: " + perStreamBytes);
            }
            if (totalBytes < perStreamBytes) {
                throw new IllegalArgumentException("totalBytes must be >= perStreamBytes");
            }
        }
    }

    public static LsfSpillPolicy disabled() {
        return new LsfSpillPolicy(false, null, 0L, 0L);
    }

    public static LsfSpillPolicy enabled(Path directory, long perStreamBytes, long totalBytes) {
        return new LsfSpillPolicy(true, directory, perStreamBytes, totalBytes);
    }

    public static LsfSpillPolicy enabled(Path directory) {
        return enabled(directory, DEFAULT_PER_STREAM_BYTES, DEFAULT_TOTAL_BYTES);
    }
}
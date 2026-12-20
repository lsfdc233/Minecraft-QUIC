package top.lsfstudio.quic.ordering;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Objects;

/**
 * Immutable identity of one Frame in one direction: (logical stream, per-stream sequence).
 * Frame v2 sequence is a uint32. For dependency references we pack a target into the
 * uint32 Dependency field as: bits 31..29 = StreamType ordinal (0..4), bits 28..0 = target
 * sequence. 0 remains DEPENDENCY_NONE. Therefore Dependency can only name targets whose
 * sequence is in 1..0x1FFFFFFF; sequences beyond that must not be used as dependency targets
 * (callers fail closed instead of truncating).
 */
public record LsfFrameRef(StreamType streamType, long sequence) {
    public static final long MAX_SEQUENCE = 0xFFFFFFFFL;
    public static final long MAX_DEPENDENCY_SEQUENCE = (1L << 29) - 1L;
    private static final long SEQUENCE_MASK = MAX_DEPENDENCY_SEQUENCE;

    public LsfFrameRef {
        Objects.requireNonNull(streamType, "streamType");
        if (sequence < 1L || sequence > MAX_SEQUENCE) {
            throw new IllegalArgumentException("sequence must be in 1..0xFFFFFFFF: " + sequence);
        }
    }

    /** Pack this target into the Dependency uint32 field; fails if the sequence is not representable. */
    public long dependencyId() {
        if (sequence > MAX_DEPENDENCY_SEQUENCE) {
            throw new IllegalArgumentException("sequence " + sequence
                    + " cannot be encoded in a 29-bit dependency target (max " + MAX_DEPENDENCY_SEQUENCE + ")");
        }
        return ((long) streamType.wireId() << 29) | sequence;
    }

    /** Decode a non-zero Dependency uint32 into the target frame reference. */
    public static LsfFrameRef fromDependency(long dependency) {
        if (dependency == 0L) {
            throw new IllegalArgumentException("dependency 0 means no dependency");
        }
        if (dependency < 0L || dependency > MAX_SEQUENCE) {
            throw new IllegalArgumentException("dependency must be a non-zero uint32: " + dependency);
        }
        int wireId = (int) (dependency >>> 29);
        long sequence = dependency & SEQUENCE_MASK;
        StreamType targetType;
        try {
            targetType = StreamType.fromWireId(wireId);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("dependency has unknown stream wireId " + wireId, e);
        }
        if (sequence == 0L) {
            throw new IllegalArgumentException("dependency target sequence must be >= 1");
        }
        return new LsfFrameRef(targetType, sequence);
    }

    /** Convenience encoder for the Dependency field. */
    public static long encodeDependency(StreamType targetStream, long targetSequence) {
        return new LsfFrameRef(targetStream, targetSequence).dependencyId();
    }

    public static boolean isEncodableDependencyTarget(long sequence) {
        return sequence >= 1L && sequence <= MAX_DEPENDENCY_SEQUENCE;
    }
}
package top.lsfstudio.quic.scheduler;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/** Immutable WDRR policy: per-stream weights and the byte unit used per weight point. */
public final class LsfSchedulingPolicy {
    /** Initial Phase 3 weights from the roadmap: S0 100, S1 80, S2 60, S3 30, S4 10. */
    public static final long DEFAULT_BASE_QUANTUM_BYTES = 256L;
    private static final EnumMap<StreamType, Integer> INITIAL_WEIGHTS = initialWeightsMap();
    private final EnumMap<StreamType, Integer> weights;
    private final long baseQuantumBytes;

    public LsfSchedulingPolicy(Map<StreamType, Integer> weights, long baseQuantumBytes) {
        Objects.requireNonNull(weights, "weights");
        if (baseQuantumBytes <= 0) {
            throw new IllegalArgumentException("baseQuantumBytes must be positive: " + baseQuantumBytes);
        }
        EnumMap<StreamType, Integer> copy = new EnumMap<>(StreamType.class);
        for (StreamType type : StreamType.values()) {
            Integer weight = weights.get(type);
            if (weight == null || weight <= 0) {
                throw new IllegalArgumentException("weight for " + type + " must be positive: " + weight);
            }
            copy.put(type, weight);
        }
        this.weights = copy;
        this.baseQuantumBytes = baseQuantumBytes;
    }

    public static LsfSchedulingPolicy initial() {
        return new LsfSchedulingPolicy(INITIAL_WEIGHTS, DEFAULT_BASE_QUANTUM_BYTES);
    }

    public int weight(StreamType type) {
        Integer value = weights.get(Objects.requireNonNull(type, "type"));
        if (value == null) {
            throw new IllegalArgumentException("Unknown stream type " + type);
        }
        return value;
    }

    public long baseQuantumBytes() {
        return baseQuantumBytes;
    }

    /** Bytes added to a backlogged stream's deficit at the start of a WDRR round. */
    public long quantumBytes(StreamType type) {
        return Math.multiplyExact((long) weight(type), baseQuantumBytes);
    }

    public LsfSchedulingPolicy withBaseQuantumBytes(long base) {
        return new LsfSchedulingPolicy(weights, base);
    }

    public Map<StreamType, Integer> weights() {
        return Collections.unmodifiableMap(new EnumMap<>(weights));
    }

    private static EnumMap<StreamType, Integer> initialWeightsMap() {
        EnumMap<StreamType, Integer> map = new EnumMap<>(StreamType.class);
        map.put(StreamType.CONTROL, 100);
        map.put(StreamType.REALTIME, 80);
        map.put(StreamType.INTERACTION, 60);
        map.put(StreamType.ENTITY, 30);
        map.put(StreamType.BULK, 10);
        return map;
    }

    /** Unmodifiable copy of the roadmap's initial weights (100/80/60/30/10). */
    public static Map<StreamType, Integer> initialWeights() {
        return Collections.unmodifiableMap(new EnumMap<>(INITIAL_WEIGHTS));
    }
}

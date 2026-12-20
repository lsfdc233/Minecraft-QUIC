package top.lsfstudio.quic.scheduler;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.EnumMap;
import java.util.Objects;

/** Per-stream signed byte deficit for WDRR. Negative values are allowed after an oversized frame. */
public final class LsfDeficitState {
    private final EnumMap<StreamType, Long> deficits = new EnumMap<>(StreamType.class);

    public LsfDeficitState() {
        for (StreamType type : StreamType.values()) {
            deficits.put(type, 0L);
        }
    }

    public long deficit(StreamType type) {
        Long value = deficits.get(Objects.requireNonNull(type, "type"));
        if (value == null) {
            throw new IllegalArgumentException("Unknown stream type " + type);
        }
        return value;
    }

    /** Adds a round quantum to this stream's deficit. */
    public void addQuantum(StreamType type, long quantumBytes) {
        if (quantumBytes <= 0) {
            throw new IllegalArgumentException("quantumBytes must be positive: " + quantumBytes);
        }
        deficits.put(type, Math.addExact(deficit(type), quantumBytes));
    }

    /** Charges the size of a selected frame; may make the deficit negative for an oversized frame. */
    public void charge(StreamType type, long frameBytes) {
        if (frameBytes <= 0) {
            throw new IllegalArgumentException("frameBytes must be positive: " + frameBytes);
        }
        deficits.put(type, Math.subtractExact(deficit(type), frameBytes));
    }

    public void reset(StreamType type) {
        Objects.requireNonNull(type, "type");
        deficits.put(type, 0L);
    }

    public void resetAll() {
        for (StreamType type : StreamType.values()) {
            deficits.put(type, 0L);
        }
    }
}

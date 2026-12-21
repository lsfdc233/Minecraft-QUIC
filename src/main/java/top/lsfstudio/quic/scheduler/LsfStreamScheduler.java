package top.lsfstudio.quic.scheduler;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Map;
import java.util.Objects;

/**
 * Weighted Deficit Round Robin core: one selected stream per call, no queue ownership or IO.
 * A round begins by adding each backlogged stream's quantum, then each stream may send frames
 * while its byte deficit is positive (remaining on the cursor across calls). A queue that is
 * empty when visited loses its remaining deficit. If only one queue is non-empty, an oversized
 * head frame may be sent while deficit is positive (driving deficit negative), so a single
 * active large-frame stream still makes progress rather than waiting for an idle period.
 */
public final class LsfStreamScheduler implements LsfScheduler {
    private final LsfSchedulingPolicy policy;
    private final LsfDeficitState deficits = new LsfDeficitState();
    private final StreamType[] order = StreamType.values();
    private int cursor;
    private boolean roundActive;

    public LsfStreamScheduler(LsfSchedulingPolicy policy) {
        this.policy = Objects.requireNonNull(policy, "policy");
    }

    public LsfSchedulingPolicy policy() {
        return policy;
    }

    @Override
    public synchronized StreamType next(Map<StreamType, Integer> headFrameSizes) {
        Objects.requireNonNull(headFrameSizes, "headFrameSizes");
        while (true) {
            int ready = 0;
            for (StreamType type : order) {
                if (size(headFrameSizes, type) > 0) {
                    ready++;
                }
            }
            if (ready == 0) {
                deficits.resetAll();
                cursor = 0;
                roundActive = false;
                return null;
            }
            if (!roundActive) {
                for (StreamType type : order) {
                    if (size(headFrameSizes, type) > 0) {
                        deficits.addQuantum(type, policy.quantumBytes(type));
                    } else {
                        deficits.reset(type);
                    }
                }
                cursor = 0;
                roundActive = true;
            }
            while (cursor < order.length) {
                StreamType type = order[cursor];
                int headBytes = size(headFrameSizes, type);
                if (headBytes <= 0) {
                    deficits.reset(type);
                    cursor++;
                    continue;
                }
                long deficit = deficits.deficit(type);
                if (deficit > 0 && (deficit >= headBytes || ready == 1)) {
                    deficits.charge(type, headBytes);
                    // Stay on this stream: the next call may serve its next head while budget remains.
                    return type;
                }
                cursor++;
            }
            roundActive = false;
        }
    }

    /** Current signed byte deficit for diagnostics (may be negative after an oversized frame). */
    public synchronized long deficit(StreamType type) {
        return deficits.deficit(Objects.requireNonNull(type, "type"));
    }

    @Override
    public synchronized void reset() {
        deficits.resetAll();
        cursor = 0;
        roundActive = false;
    }

    private static int size(Map<StreamType, Integer> headFrameSizes, StreamType type) {
        Integer value = headFrameSizes.get(type);
        return value == null ? 0 : value;
    }
}

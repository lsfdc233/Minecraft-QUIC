package top.lsfstudio.quic.scheduler;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Phase 5A: the scheduler exposes its per-stream deficit for diagnostics without changing WDRR. */
class LsfSchedulerDeficitDiagnosticsTest {
    @Test
    void deficitGetterReflectsQuantumChargeAndReset() {
        LsfStreamScheduler scheduler = new LsfStreamScheduler(LsfSchedulingPolicy.initial());
        for (StreamType type : StreamType.values()) {
            assertEquals(0L, scheduler.deficit(type));
        }
        StreamType selected = scheduler.next(Map.of(StreamType.REALTIME, 10));
        assertEquals(StreamType.REALTIME, selected);
        assertEquals(scheduler.policy().quantumBytes(StreamType.REALTIME) - 10L,
                scheduler.deficit(StreamType.REALTIME));
        assertEquals(0L, scheduler.deficit(StreamType.BULK));
        scheduler.reset();
        assertEquals(0L, scheduler.deficit(StreamType.REALTIME));
        assertThrows(NullPointerException.class, () -> scheduler.deficit(null));
    }
}

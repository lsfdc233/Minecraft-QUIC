package top.lsfstudio.quic.scheduler;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 3A deterministic WDRR core acceptance: default Phase 3 policy, fixed frame sizes, exact
 * per-round byte windows, convergence under unequal frame sizes, bounded gaps for BULK and
 * oversized/single-active progress. Pure scheduler evidence only (no IO, no network).
 */
class Phase3WdrrCoreAcceptanceTest {
    private static final StreamType[] ORDER = StreamType.values();

    private static EnumMap<StreamType, Integer> heads(int control, int realtime, int interaction,
                                                      int entity, int bulk) {
        EnumMap<StreamType, Integer> map = new EnumMap<>(StreamType.class);
        map.put(StreamType.CONTROL, control);
        map.put(StreamType.REALTIME, realtime);
        map.put(StreamType.INTERACTION, interaction);
        map.put(StreamType.ENTITY, entity);
        map.put(StreamType.BULK, bulk);
        return map;
    }

    @Test
    void defaultPolicyYieldsExactWeightedByteWindowsForUniformFramesAndNeverStarvesBulk() {
        LsfSchedulingPolicy policy = LsfSchedulingPolicy.initial();
        assertEquals(100, policy.weight(StreamType.CONTROL));
        assertEquals(80, policy.weight(StreamType.REALTIME));
        assertEquals(60, policy.weight(StreamType.INTERACTION));
        assertEquals(30, policy.weight(StreamType.ENTITY));
        assertEquals(10, policy.weight(StreamType.BULK));
        assertEquals(256L, policy.baseQuantumBytes());
        assertEquals(25_600L, policy.quantumBytes(StreamType.CONTROL));
        assertEquals(20_480L, policy.quantumBytes(StreamType.REALTIME));
        assertEquals(15_360L, policy.quantumBytes(StreamType.INTERACTION));
        assertEquals(7_680L, policy.quantumBytes(StreamType.ENTITY));
        assertEquals(2_560L, policy.quantumBytes(StreamType.BULK));
        assertEquals(71_680L, 25_600L + 20_480L + 15_360L + 7_680L + 2_560L);

        // Fixed 2560-byte frame = 10 x base quantum, so one quantum is an integral frame count.
        EnumMap<StreamType, Integer> uniform = heads(2560, 2560, 2560, 2560, 2560);
        LsfStreamScheduler scheduler = new LsfStreamScheduler(policy);
        List<StreamType> sequence = new ArrayList<>();
        for (int i = 0; i < 280; i++) { // 10 full rounds of 28 handoffs
            StreamType selected = scheduler.next(uniform);
            assertNotNull(selected);
            sequence.add(selected);
        }
        // Same policy, separate instance => byte-for-byte identical handoff sequence.
        LsfStreamScheduler twin = new LsfStreamScheduler(policy);
        for (int i = 0; i < 280; i++) {
            assertEquals(sequence.get(i), twin.next(uniform), "deterministic handoff at " + i);
        }

        int[] expectedFrames = {10, 8, 6, 3, 1}; // quantum / 2560 => weight / 10
        long[] expectedBytes = {25_600L, 20_480L, 15_360L, 7_680L, 2_560L};
        EnumMap<StreamType, Integer> totals = new EnumMap<>(StreamType.class);
        for (StreamType type : ORDER) {
            totals.put(type, 0);
        }
        for (int round = 0; round < 10; round++) {
            int at = round * 28;
            long windowBytes = 0L;
            for (int s = 0; s < ORDER.length; s++) {
                StreamType type = ORDER[s];
                assertEquals(Math.toIntExact(policy.quantumBytes(type) / 2560), expectedFrames[s]);
                assertEquals(expectedBytes[s], policy.quantumBytes(type));
                for (int k = 0; k < expectedFrames[s]; k++) {
                    assertEquals(type, sequence.get(at++), "round " + round + " frame " + k);
                }
                totals.merge(type, expectedFrames[s], Integer::sum);
            }
            assertEquals(28, at - round * 28);
            for (int i = round * 28; i < at; i++) {
                windowBytes += uniform.get(sequence.get(i));
            }
            assertEquals(71_680L, windowBytes, "one round consumes exactly the sum of the five quanta");
        }
        assertEquals(100, totals.get(StreamType.CONTROL), "high weight gets the most opportunities");
        assertEquals(80, totals.get(StreamType.REALTIME));
        assertEquals(60, totals.get(StreamType.INTERACTION));
        assertEquals(30, totals.get(StreamType.ENTITY));
        assertEquals(10, totals.get(StreamType.BULK), "lowest weight is still served every round");
        assertTrue(totals.get(StreamType.CONTROL) > totals.get(StreamType.REALTIME));
        assertTrue(totals.get(StreamType.REALTIME) > totals.get(StreamType.INTERACTION));
        assertTrue(totals.get(StreamType.INTERACTION) > totals.get(StreamType.ENTITY));
        assertTrue(totals.get(StreamType.ENTITY) > totals.get(StreamType.BULK));
        // Each 28-frame window contains BULK once; the gap is exactly one round (28 handoffs).
        int lastBulk = -1;
        for (int i = 0; i < sequence.size(); i++) {
            if (sequence.get(i) == StreamType.BULK) {
                if (lastBulk >= 0) {
                    assertEquals(28, i - lastBulk, "BULK gap must never exceed one WDRR round");
                }
                assertEquals(27, i % 28, "BULK is last in each round by stream order and weight");
                lastBulk = i;
            }
        }
        assertTrue(lastBulk >= 0);
    }

    @Test
    void unequalFixedFrameSizesConvergeToWeightProportionalByteSharesWithBoundedGaps() {
        // Every stream has a different fixed frame size, including BULK frames larger than its quantum.
        EnumMap<StreamType, Integer> mixed = heads(512, 320, 768, 129, 3000);
        LsfSchedulingPolicy policy = LsfSchedulingPolicy.initial();
        LsfStreamScheduler scheduler = new LsfStreamScheduler(policy);
        EnumMap<StreamType, Long> bytes = new EnumMap<>(StreamType.class);
        EnumMap<StreamType, Integer> counts = new EnumMap<>(StreamType.class);
        EnumMap<StreamType, Integer> last = new EnumMap<>(StreamType.class);
        EnumMap<StreamType, Integer> maxGap = new EnumMap<>(StreamType.class);
        for (StreamType type : ORDER) {
            bytes.put(type, 0L);
            counts.put(type, 0);
            last.put(type, -1);
            maxGap.put(type, 0);
        }
        int steps = 14_000;
        for (int i = 0; i < steps; i++) {
            StreamType selected = scheduler.next(mixed);
            assertNotNull(selected);
            counts.merge(selected, 1, Integer::sum);
            bytes.merge(selected, (long) mixed.get(selected), Long::sum);
            int previous = last.get(selected);
            maxGap.put(selected, Math.max(maxGap.get(selected), previous < 0 ? i + 1 : i - previous));
            last.put(selected, i);
        }
        // Exact deterministic counts/bytes (regression anchor for the fixed Phase 3 weights).
        assertEquals(3605, counts.get(StreamType.CONTROL));
        assertEquals(4608, counts.get(StreamType.REALTIME));
        assertEquals(1440, counts.get(StreamType.INTERACTION));
        assertEquals(4286, counts.get(StreamType.ENTITY));
        assertEquals(61, counts.get(StreamType.BULK));
        assertEquals(1_845_760L, (long) bytes.get(StreamType.CONTROL));
        assertEquals(1_474_560L, (long) bytes.get(StreamType.REALTIME));
        assertEquals(1_105_920L, (long) bytes.get(StreamType.INTERACTION));
        assertEquals(552_894L, (long) bytes.get(StreamType.ENTITY));
        assertEquals(183_000L, (long) bytes.get(StreamType.BULK));
        long total = bytes.values().stream().mapToLong(Long::longValue).sum();
        assertEquals(5_162_134L, total);
        double weightSum = 0;
        for (StreamType type : ORDER) {
            weightSum += policy.weight(type);
        }
        assertEquals(280.0, weightSum);
        for (StreamType type : ORDER) {
            double expectedShare = policy.weight(type) / weightSum;
            double actualShare = bytes.get(type) / (double) total;
            assertEquals(expectedShare, actualShare, 0.001,
                    "byte share must converge to weight share within 0.1 percentage point for " + type);
            assertTrue(maxGap.get(type) < 1000,
                    "no permanent starvation: " + type + " max gap " + maxGap.get(type));
        }
    }

    @Test
    void oversizedBulkFramesAccumulateBudgetOverRoundsAndAreNotStarved() {
        // BULK head is 10000 bytes, almost four times its 2560-byte quantum. It can only be served
        // after several rounds of accumulated budget, but it must still eventually progress.
        EnumMap<StreamType, Integer> sizes = heads(100, 100, 100, 100, 10_000);
        LsfStreamScheduler scheduler = new LsfStreamScheduler(LsfSchedulingPolicy.initial());
        EnumMap<StreamType, Integer> counts = new EnumMap<>(StreamType.class);
        EnumMap<StreamType, Long> bytes = new EnumMap<>(StreamType.class);
        EnumMap<StreamType, Integer> last = new EnumMap<>(StreamType.class);
        EnumMap<StreamType, Integer> maxGap = new EnumMap<>(StreamType.class);
        for (StreamType type : ORDER) {
            counts.put(type, 0);
            bytes.put(type, 0L);
            last.put(type, -1);
            maxGap.put(type, 0);
        }
        int steps = 15_000;
        for (int i = 0; i < steps; i++) {
            StreamType selected = scheduler.next(sizes);
            assertNotNull(selected);
            counts.merge(selected, 1, Integer::sum);
            bytes.merge(selected, (long) sizes.get(selected), Long::sum);
            int previous = last.get(selected);
            maxGap.put(selected, Math.max(maxGap.get(selected), previous < 0 ? i + 1 : i - previous));
            last.put(selected, i);
        }
        assertEquals(5, counts.get(StreamType.BULK), "oversized BULK must be served repeatedly, not starved");
        assertEquals(50_000L, (long) bytes.get(StreamType.BULK));
        assertEquals(5632, counts.get(StreamType.CONTROL));
        assertEquals(4505, counts.get(StreamType.REALTIME));
        assertEquals(3246, counts.get(StreamType.INTERACTION));
        assertEquals(1612, counts.get(StreamType.ENTITY));
        assertEquals(2768, maxGap.get(StreamType.BULK), "bounded wait for oversized BULK in this window");
        assertTrue(maxGap.get(StreamType.CONTROL) <= 438);
        assertTrue(maxGap.get(StreamType.REALTIME) <= 489);
        assertTrue(maxGap.get(StreamType.INTERACTION) <= 540);
        assertTrue(maxGap.get(StreamType.ENTITY) <= 617);
        for (StreamType type : ORDER) {
            assertTrue(counts.get(type) > 0, "every backlogged stream must make progress: " + type);
        }
    }

    @Test
    void singleActiveOversizedStreamKeepsMakingProgressAcrossRepeatedCalls() {
        LsfStreamScheduler scheduler = new LsfStreamScheduler(LsfSchedulingPolicy.initial());
        EnumMap<StreamType, Integer> onlyBulk = new EnumMap<>(StreamType.class);
        onlyBulk.put(StreamType.BULK, 100_000);
        for (int call = 0; call < 5; call++) {
            assertEquals(StreamType.BULK, scheduler.next(onlyBulk),
                    "the only active stream may drive its deficit negative and must still progress on call " + call);
        }
        // Resetting clears deficit/cursor so the next call begins a fresh budget.
        scheduler.reset();
        assertEquals(StreamType.BULK, scheduler.next(onlyBulk));
    }
}

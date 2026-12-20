package top.lsfstudio.quic.scheduler;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfStreamSchedulerTest {
    private static EnumMap<StreamType, Integer> heads(int control, int realtime, int interaction, int entity, int bulk) {
        EnumMap<StreamType, Integer> map = new EnumMap<>(StreamType.class);
        map.put(StreamType.CONTROL, control);
        map.put(StreamType.REALTIME, realtime);
        map.put(StreamType.INTERACTION, interaction);
        map.put(StreamType.ENTITY, entity);
        map.put(StreamType.BULK, bulk);
        return map;
    }

    private static LsfSchedulingPolicy unitPolicy() {
        return new LsfSchedulingPolicy(LsfSchedulingPolicy.initialWeights(), 1L);
    }

    @Test
    void initialPolicyUsesRoadmapWeightsAndRejectsInvalidPolicy() {
        LsfSchedulingPolicy policy = LsfSchedulingPolicy.initial();
        assertEquals(100, policy.weight(StreamType.CONTROL));
        assertEquals(80, policy.weight(StreamType.REALTIME));
        assertEquals(60, policy.weight(StreamType.INTERACTION));
        assertEquals(30, policy.weight(StreamType.ENTITY));
        assertEquals(10, policy.weight(StreamType.BULK));
        assertEquals(LsfSchedulingPolicy.DEFAULT_BASE_QUANTUM_BYTES, policy.baseQuantumBytes());
        assertEquals(100L * policy.baseQuantumBytes(), policy.quantumBytes(StreamType.CONTROL));
        assertEquals(10L * policy.baseQuantumBytes(), policy.quantumBytes(StreamType.BULK));
        assertEquals(10L, unitPolicy().quantumBytes(StreamType.BULK));
        assertEquals(60L, unitPolicy().quantumBytes(StreamType.INTERACTION));
        assertEquals(80L, unitPolicy().quantumBytes(StreamType.REALTIME));
        assertEquals(30L, unitPolicy().quantumBytes(StreamType.ENTITY));

        Map<StreamType, Integer> missingBulk = new EnumMap<>(LsfSchedulingPolicy.initialWeights());
        missingBulk.remove(StreamType.BULK);
        assertThrows(IllegalArgumentException.class, () -> new LsfSchedulingPolicy(missingBulk, 1L));
        Map<StreamType, Integer> zero = new EnumMap<>(LsfSchedulingPolicy.initialWeights());
        zero.put(StreamType.REALTIME, 0);
        assertThrows(IllegalArgumentException.class, () -> new LsfSchedulingPolicy(zero, 1L));
        assertThrows(IllegalArgumentException.class, () -> new LsfSchedulingPolicy(LsfSchedulingPolicy.initialWeights(), 0L));
        assertThrows(NullPointerException.class, () -> new LsfStreamScheduler(null));
    }

    @Test
    void weightedRoundRobinServesExactWeightProportionalFrameCountsForEqualFrames() {
        LsfStreamScheduler scheduler = new LsfStreamScheduler(unitPolicy());
        EnumMap<StreamType, Integer> available = heads(10, 10, 10, 10, 10);
        EnumMap<StreamType, Integer> counts = new EnumMap<>(StreamType.class);
        for (StreamType type : StreamType.values()) {
            counts.put(type, 0);
        }
        for (int i = 0; i < 28; i++) {
            StreamType selected = scheduler.next(available);
            counts.merge(selected, 1, Integer::sum);
        }
        assertEquals(10, counts.get(StreamType.CONTROL));
        assertEquals(8, counts.get(StreamType.REALTIME));
        assertEquals(6, counts.get(StreamType.INTERACTION));
        assertEquals(3, counts.get(StreamType.ENTITY));
        assertEquals(1, counts.get(StreamType.BULK));
        // The first round serves each stream in StreamType order, exhausting its byte quantum.
        List<StreamType> first28 = new ArrayList<>();
        LsfStreamScheduler orderScheduler = new LsfStreamScheduler(unitPolicy());
        for (int i = 0; i < 28; i++) {
            first28.add(orderScheduler.next(available));
        }
        assertEquals(StreamType.CONTROL, first28.get(0));
        assertEquals(StreamType.CONTROL, first28.get(9));
        assertEquals(StreamType.REALTIME, first28.get(10));
        assertEquals(StreamType.REALTIME, first28.get(17));
        assertEquals(StreamType.INTERACTION, first28.get(18));
        assertEquals(StreamType.ENTITY, first28.get(24));
        assertEquals(StreamType.BULK, first28.get(27));
        // Next call starts a fresh round with the same weights.
        assertEquals(StreamType.CONTROL, orderScheduler.next(available));
    }

    @Test
    void oversizedBulkFrameDoesNotStarveOrPermanentlyBlockOtherStreams() {
        LsfStreamScheduler scheduler = new LsfStreamScheduler(unitPolicy());
        EnumMap<StreamType, Integer> available = heads(20, 100, 20, 20, 500);
        EnumMap<StreamType, Integer> counts = new EnumMap<>(StreamType.class);
        for (StreamType type : StreamType.values()) {
            counts.put(type, 0);
        }
        for (int i = 0; i < 1500; i++) {
            StreamType selected = scheduler.next(available);
            assertTrue(selected != null);
            counts.merge(selected, 1, Integer::sum);
        }
        for (StreamType type : StreamType.values()) {
            assertTrue(counts.get(type) > 0, "stream must eventually be scheduled: " + type + " counts=" + counts);
        }
        assertTrue(counts.get(StreamType.REALTIME) > counts.get(StreamType.BULK),
                "higher-weight REALTIME should receive more frames than oversized BULK: " + counts);
        assertTrue(counts.get(StreamType.CONTROL) > counts.get(StreamType.BULK));
    }

    @Test
    void aSingleActiveStreamStillMakesProgressWithAnOversizedHead() {
        LsfStreamScheduler scheduler = new LsfStreamScheduler(unitPolicy());
        EnumMap<StreamType, Integer> onlyBulk = new EnumMap<>(StreamType.class);
        onlyBulk.put(StreamType.BULK, 100_000);
        assertEquals(StreamType.BULK, scheduler.next(onlyBulk),
                "no other queue is ready; the positive deficit permits one oversized frame");
        scheduler.reset();
        assertEquals(StreamType.BULK, scheduler.next(onlyBulk), "reset starts a fresh budget");
    }

    @Test
    void emptyQueuesReturnNullAndResetRoundState() {
        LsfStreamScheduler scheduler = new LsfStreamScheduler(unitPolicy());
        EnumMap<StreamType, Integer> available = heads(10, 10, 10, 10, 10);
        for (int i = 0; i < 3; i++) {
            assertEquals(StreamType.CONTROL, scheduler.next(available));
        }
        assertNull(scheduler.next(Map.of()));
        // A new round starts clean after an empty call (the partially used CONTROL deficit is gone).
        EnumMap<StreamType, Integer> counts = new EnumMap<>(StreamType.class);
        for (StreamType type : StreamType.values()) {
            counts.put(type, 0);
        }
        for (int i = 0; i < 28; i++) {
            counts.merge(scheduler.next(available), 1, Integer::sum);
        }
        assertEquals(10, counts.get(StreamType.CONTROL));
        assertEquals(8, counts.get(StreamType.REALTIME));
        assertEquals(6, counts.get(StreamType.INTERACTION));
        assertEquals(3, counts.get(StreamType.ENTITY));
        assertEquals(1, counts.get(StreamType.BULK));
    }

    @Test
    void explicitResetRebalancesAfterPartialRound() {
        LsfStreamScheduler scheduler = new LsfStreamScheduler(unitPolicy());
        EnumMap<StreamType, Integer> available = heads(10, 10, 10, 10, 10);
        for (int i = 0; i < 12; i++) {
            scheduler.next(available);
        }
        scheduler.reset();
        assertEquals(StreamType.CONTROL, scheduler.next(available));
    }

    @Test
    void deficitStateAllowsDebtFromOversizedFramesAndResets() {
        LsfDeficitState state = new LsfDeficitState();
        assertEquals(0L, state.deficit(StreamType.BULK));
        state.addQuantum(StreamType.BULK, 10L);
        state.charge(StreamType.BULK, 25L);
        assertEquals(-15L, state.deficit(StreamType.BULK));
        state.addQuantum(StreamType.BULK, 10L);
        assertEquals(-5L, state.deficit(StreamType.BULK));
        state.reset(StreamType.BULK);
        assertEquals(0L, state.deficit(StreamType.BULK));
        state.addQuantum(StreamType.CONTROL, 100L);
        state.charge(StreamType.CONTROL, 30L);
        state.resetAll();
        for (StreamType type : StreamType.values()) {
            assertEquals(0L, state.deficit(type));
        }
        assertThrows(IllegalArgumentException.class, () -> state.addQuantum(StreamType.BULK, 0L));
        assertThrows(IllegalArgumentException.class, () -> state.charge(StreamType.BULK, 0L));
        assertThrows(NullPointerException.class, () -> state.deficit(null));
    }
}
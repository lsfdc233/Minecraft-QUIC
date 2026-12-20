package top.lsfstudio.quic.coalescing;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfPacketClassifier.Direction;
import top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfPacketCoalescerTest {
    private static final class PlayerPositionSnapshot {
    }

    private static final class LooksLikeMovePlayerPositionPacket {
    }

    private static final class AttackPacket {
    }

    private static LsfCoalescingPolicy policy() {
        LsfPacketSemanticRegistry registry = new LsfPacketSemanticRegistry();
        registry.register(PlayerPositionSnapshot.class, Direction.SERVERBOUND, ProtocolState.PLAY,
                LsfPacketSemantics.PLAYER_POSITION_SNAPSHOT);
        return new LsfCoalescingPolicy(registry);
    }

    private static LsfPacketDescriptor descriptor(StreamType stream, Class<?> packetClass, String slot) {
        return new LsfPacketDescriptor(stream, packetClass, Direction.SERVERBOUND, ProtocolState.PLAY, slot);
    }

    private static List<String> payloads(LsfPacketCoalescer<String> coalescer, StreamType type) {
        return coalescer.pending(type).stream().map(LsfPendingPacket::payload).toList();
    }

    @Test
    void replacesOnlyTheTailSnapshotInPlaceWithNewPayloadAndTimestamp() {
        LsfPacketCoalescer<String> coalescer = new LsfPacketCoalescer<>(policy());
        LsfPacketDescriptor position = descriptor(StreamType.REALTIME, PlayerPositionSnapshot.class, "player");
        assertEquals(LsfPacketCoalescer.OfferOutcome.APPENDED, coalescer.offer(position, "pos1", 10L));
        assertEquals(1, coalescer.pendingCount(StreamType.REALTIME));
        assertEquals(LsfPacketCoalescer.OfferOutcome.REPLACED, coalescer.offer(position, "pos2", 20L));
        assertEquals(1, coalescer.pendingCount(StreamType.REALTIME));
        assertEquals(1, coalescer.totalPending());
        LsfPendingPacket<String> pending = coalescer.pending(StreamType.REALTIME).get(0);
        assertEquals("pos2", pending.payload());
        assertEquals(20L, pending.enqueueNanos());
        assertEquals(position, pending.descriptor());
        assertEquals(1, coalescer.pending(StreamType.REALTIME).size(), "no duplicate snapshot after replacement");
        assertThrows(UnsupportedOperationException.class, () -> coalescer.pending(StreamType.REALTIME).clear());
    }

    @Test
    void interveningOperationBreaksTailCoalescingAndIsNeverDroppedOrReordered() {
        LsfPacketCoalescer<String> coalescer = new LsfPacketCoalescer<>(policy());
        LsfPacketDescriptor position = descriptor(StreamType.REALTIME, PlayerPositionSnapshot.class, "player");
        LsfPacketDescriptor attack = descriptor(StreamType.REALTIME, AttackPacket.class, "player");
        assertEquals(LsfPacketCoalescer.OfferOutcome.APPENDED, coalescer.offer(position, "pos1", 1L));
        assertEquals(LsfPacketCoalescer.OfferOutcome.APPENDED, coalescer.offer(attack, "attack", 2L));
        assertEquals(LsfPacketCoalescer.OfferOutcome.APPENDED, coalescer.offer(position, "pos2", 3L),
                "tail is an attack, so pos2 must be appended rather than replacing pos1 across the action");
        assertEquals(List.of("pos1", "attack", "pos2"), payloads(coalescer, StreamType.REALTIME));

        assertEquals(LsfPacketCoalescer.OfferOutcome.REPLACED, coalescer.offer(position, "pos3", 4L));
        assertEquals(List.of("pos1", "attack", "pos3"), payloads(coalescer, StreamType.REALTIME));
        assertEquals(3, coalescer.totalPending(), "no operation was dropped");
        assertTrue(coalescer.pending(StreamType.REALTIME).stream()
                .anyMatch(packet -> "attack".equals(packet.payload())));
    }

    @Test
    void differentSlotOrStreamIsNeverReplaced() {
        LsfPacketCoalescer<String> coalescer = new LsfPacketCoalescer<>(policy());
        LsfPacketDescriptor player = descriptor(StreamType.REALTIME, PlayerPositionSnapshot.class, "player");
        LsfPacketDescriptor entity = descriptor(StreamType.REALTIME, PlayerPositionSnapshot.class, "entity:7");
        LsfPacketDescriptor otherStream = descriptor(StreamType.BULK, PlayerPositionSnapshot.class, "entity:7");
        assertEquals(LsfPacketCoalescer.OfferOutcome.APPENDED, coalescer.offer(player, "p1", 0L));
        assertEquals(LsfPacketCoalescer.OfferOutcome.APPENDED, coalescer.offer(entity, "e1", 1L),
                "different subject slot must not replace the player snapshot");
        assertEquals(LsfPacketCoalescer.OfferOutcome.REPLACED, coalescer.offer(entity, "e2", 2L));
        assertEquals(List.of("p1", "e2"), payloads(coalescer, StreamType.REALTIME));
        assertEquals(LsfPacketCoalescer.OfferOutcome.APPENDED, coalescer.offer(otherStream, "b1", 3L),
                "coalescing never crosses StreamType");
        assertEquals(1, coalescer.pendingCount(StreamType.BULK));
        assertEquals(3, coalescer.totalPending());
    }

    @Test
    void onlyStillPendingPacketsCanBeReplacedAndResetClearsStaging() {
        LsfPacketCoalescer<String> coalescer = new LsfPacketCoalescer<>(policy());
        LsfPacketDescriptor position = descriptor(StreamType.REALTIME, PlayerPositionSnapshot.class, "player");
        assertEquals(LsfPacketCoalescer.OfferOutcome.APPENDED, coalescer.offer(position, "pos1", 0L));
        LsfPendingPacket<String> sent = coalescer.poll(StreamType.REALTIME);
        assertNotNull(sent);
        assertEquals("pos1", sent.payload());
        assertEquals(0, coalescer.totalPending());
        assertEquals(LsfPacketCoalescer.OfferOutcome.APPENDED, coalescer.offer(position, "pos2", 1L),
                "the polled/sent packet is no longer available for coalescing");
        assertEquals(LsfPacketCoalescer.OfferOutcome.REPLACED, coalescer.offer(position, "pos3", 2L));
        assertEquals(List.of("pos3"), payloads(coalescer, StreamType.REALTIME));
        assertEquals(null, coalescer.poll(StreamType.CONTROL));
        coalescer.reset();
        assertEquals(0, coalescer.totalPending());
        assertTrue(coalescer.pending(StreamType.REALTIME).isEmpty());
    }

    @Test
    void moveOrPositionNamedButUnregisteredPacketsAndAttacksNeverCoalesce() {
        for (Class<?> unregistered : new Class<?>[]{LooksLikeMovePlayerPositionPacket.class, AttackPacket.class}) {
            LsfPacketCoalescer<String> coalescer = new LsfPacketCoalescer<>(policy());
            LsfPacketDescriptor descriptor = descriptor(StreamType.REALTIME, unregistered, "player");
            assertEquals(LsfPacketCoalescer.OfferOutcome.APPENDED, coalescer.offer(descriptor, "one", 0L));
            assertEquals(LsfPacketCoalescer.OfferOutcome.APPENDED, coalescer.offer(descriptor, "two", 1L),
                    "unregistered packet must never be replaced, even with an identical descriptor");
            assertEquals(List.of("one", "two"), payloads(coalescer, StreamType.REALTIME));
            assertEquals(2, coalescer.totalPending());
        }
    }

    @Test
    void invalidArgumentsAreRejected() {
        LsfPacketCoalescer<String> coalescer = new LsfPacketCoalescer<>(policy());
        LsfPacketDescriptor position = descriptor(StreamType.REALTIME, PlayerPositionSnapshot.class, "player");
        assertThrows(NullPointerException.class, () -> coalescer.offer(null, "x", 0L));
        assertThrows(NullPointerException.class, () -> coalescer.offer(position, null, 0L));
        assertThrows(IllegalArgumentException.class, () -> coalescer.offer(position, "x", -1L));
        assertThrows(NullPointerException.class, () -> coalescer.pending(null));
        assertThrows(NullPointerException.class, () -> new LsfPacketCoalescer<String>(null));
        assertThrows(IllegalArgumentException.class, () -> new LsfPacketDescriptor(StreamType.REALTIME,
                PlayerPositionSnapshot.class, Direction.SERVERBOUND, ProtocolState.PLAY, "  "));
    }

    @Test
    void pendingFrameCapacityRejectsNewAppendButStillAllowsTailReplacement() {
        LsfPacketCoalescer<String> bounded = new LsfPacketCoalescer<>(policy(), 2);
        assertEquals(2, bounded.maxPendingFrames());
        LsfPacketDescriptor first = descriptor(StreamType.ENTITY, PlayerPositionSnapshot.class, "entity:1");
        LsfPacketDescriptor second = descriptor(StreamType.ENTITY, PlayerPositionSnapshot.class, "entity:2");
        LsfPacketDescriptor third = descriptor(StreamType.ENTITY, PlayerPositionSnapshot.class, "entity:3");
        assertEquals(LsfPacketCoalescer.OfferOutcome.APPENDED, bounded.offer(first, "one", 0L));
        assertEquals(LsfPacketCoalescer.OfferOutcome.APPENDED, bounded.offer(second, "two", 0L));
        assertThrows(IllegalStateException.class, () -> bounded.offer(third, "three", 0L));
        assertEquals(2, bounded.totalPending());
        assertEquals(LsfPacketCoalescer.OfferOutcome.REPLACED, bounded.offer(second, "two-new", 1L),
                "capacity must not block replacing the tail snapshot");
        assertEquals(2, bounded.totalPending());
    }
}
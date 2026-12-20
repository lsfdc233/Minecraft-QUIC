package top.lsfstudio.quic.ordering;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.StreamType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LsfSequenceTrackerTest {
    @Test
    void inboundAdvancesOnlyOnAcceptedAndClassifiesDuplicateGapAndInvalid() {
        LsfSequenceTracker tracker = new LsfSequenceTracker();
        assertEquals(1L, tracker.expectedInbound(StreamType.CONTROL));
        assertEquals(LsfSequenceTracker.InboundResult.ACCEPTED, tracker.acceptInbound(StreamType.CONTROL, 1L));
        assertEquals(2L, tracker.expectedInbound(StreamType.CONTROL));
        assertEquals(LsfSequenceTracker.InboundResult.DUPLICATE, tracker.acceptInbound(StreamType.CONTROL, 1L));
        assertEquals(2L, tracker.expectedInbound(StreamType.CONTROL), "duplicate must not advance");
        assertEquals(LsfSequenceTracker.InboundResult.OUT_OF_ORDER, tracker.acceptInbound(StreamType.CONTROL, 3L));
        assertEquals(2L, tracker.expectedInbound(StreamType.CONTROL), "gap must not advance");
        assertEquals(LsfSequenceTracker.InboundResult.INVALID_SEQUENCE, tracker.acceptInbound(StreamType.CONTROL, 0L));
        assertEquals(LsfSequenceTracker.InboundResult.INVALID_SEQUENCE, tracker.acceptInbound(StreamType.CONTROL, LsfFrameRef.MAX_SEQUENCE + 1L));
        assertEquals(LsfSequenceTracker.InboundResult.ACCEPTED, tracker.acceptInbound(StreamType.CONTROL, 2L));
        assertEquals(3L, tracker.expectedInbound(StreamType.CONTROL));
        assertEquals(1L, tracker.expectedInbound(StreamType.BULK), "other streams are independent");
    }

    @Test
    void outboundAndInboundCountsAreIndependentPerStreamAndDirection() {
        LsfSequenceTracker tracker = new LsfSequenceTracker();
        assertEquals(1L, tracker.reserveOutbound(StreamType.CONTROL));
        assertEquals(2L, tracker.nextOutbound(StreamType.CONTROL));
        assertEquals(1L, tracker.expectedInbound(StreamType.CONTROL));
        assertEquals(LsfSequenceTracker.InboundResult.ACCEPTED, tracker.acceptInbound(StreamType.CONTROL, 1L));
        assertEquals(2L, tracker.expectedInbound(StreamType.CONTROL));
        assertEquals(2L, tracker.nextOutbound(StreamType.CONTROL), "inbound must not consume outbound");
        assertEquals(2L, tracker.reserveOutbound(StreamType.CONTROL));
        assertEquals(1L, tracker.reserveOutbound(StreamType.BULK));
        assertEquals(1L, tracker.expectedInbound(StreamType.BULK));
    }

    @Test
    void bothDirectionsWrapFromUint32MaxBackTo1SkippingZero() {
        LsfSequenceTracker tracker = new LsfSequenceTracker();
        tracker.setNext(StreamType.CONTROL, LsfSequenceTracker.Direction.OUTBOUND, LsfFrameRef.MAX_SEQUENCE);
        assertEquals(LsfFrameRef.MAX_SEQUENCE, tracker.reserveOutbound(StreamType.CONTROL));
        assertEquals(1L, tracker.nextOutbound(StreamType.CONTROL));
        assertEquals(1L, tracker.reserveOutbound(StreamType.CONTROL));
        assertEquals(2L, tracker.nextOutbound(StreamType.CONTROL));
        tracker.setNext(StreamType.CONTROL, LsfSequenceTracker.Direction.INBOUND, LsfFrameRef.MAX_SEQUENCE);
        assertEquals(LsfSequenceTracker.InboundResult.ACCEPTED,
                tracker.acceptInbound(StreamType.CONTROL, LsfFrameRef.MAX_SEQUENCE));
        assertEquals(1L, tracker.expectedInbound(StreamType.CONTROL));
        assertEquals(LsfSequenceTracker.InboundResult.ACCEPTED, tracker.acceptInbound(StreamType.CONTROL, 1L));
        assertEquals(2L, tracker.expectedInbound(StreamType.CONTROL));
    }

    @Test
    void resetRebuildsExpectationsAndReconnectResetsAllStreams() {
        LsfSequenceTracker tracker = new LsfSequenceTracker();
        tracker.reserveOutbound(StreamType.REALTIME);
        tracker.acceptInbound(StreamType.REALTIME, 1L);
        tracker.reserveOutbound(StreamType.BULK);
        tracker.reset(StreamType.REALTIME);
        assertEquals(1L, tracker.nextOutbound(StreamType.REALTIME));
        assertEquals(1L, tracker.expectedInbound(StreamType.REALTIME));
        assertEquals(2L, tracker.nextOutbound(StreamType.BULK), "other streams unaffected by single reset");
        tracker.setNext(StreamType.ENTITY, LsfSequenceTracker.Direction.OUTBOUND, 7L);
        tracker.reconnect();
        for (StreamType type : StreamType.values()) {
            assertEquals(1L, tracker.nextOutbound(type));
            assertEquals(1L, tracker.expectedInbound(type));
        }
        assertThrows(IllegalArgumentException.class,
                () -> tracker.setNext(StreamType.CONTROL, LsfSequenceTracker.Direction.OUTBOUND, 0L));
        assertThrows(NullPointerException.class, () -> tracker.expectedInbound(null));
    }
}

package top.lsfstudio.quic.backpressure;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfFlowControllerTest {
    @Test
    void connectionAndPerStreamWritableStateAreTrackedIndependently() {
        LsfFlowController flow = new LsfFlowController();
        for (StreamType type : StreamType.values()) {
            assertTrue(flow.isWritable(type));
        }
        flow.blockStream(StreamType.REALTIME);
        assertFalse(flow.isWritable(StreamType.REALTIME));
        assertTrue(flow.isWritable(StreamType.CONTROL));
        assertTrue(flow.isStreamBlocked(StreamType.REALTIME));
        assertEquals(Set.of(StreamType.REALTIME), flow.blockedStreams());
        flow.blockStream(StreamType.BULK);
        assertEquals(Set.of(StreamType.REALTIME, StreamType.BULK), flow.blockedStreams());
        flow.unblockStream(StreamType.REALTIME);
        assertTrue(flow.isWritable(StreamType.REALTIME));
        assertFalse(flow.isWritable(StreamType.BULK));

        flow.setConnectionWritable(false);
        assertFalse(flow.isConnectionWritable());
        for (StreamType type : StreamType.values()) {
            assertFalse(flow.isWritable(type), "scope blocked stream should be writable when connection is not: " + type);
        }
        flow.setConnectionWritable(true);
        assertTrue(flow.isWritable(StreamType.CONTROL));
        assertFalse(flow.isWritable(StreamType.BULK));

        flow.reset();
        assertTrue(flow.isConnectionWritable());
        assertTrue(flow.blockedStreams().isEmpty());
        for (StreamType type : StreamType.values()) {
            assertTrue(flow.isWritable(type));
        }
    }

    @Test
    void blockedStreamsSnapshotIsUnmodifiableAndNullsAreRejected() {
        LsfFlowController flow = new LsfFlowController();
        flow.blockStream(StreamType.ENTITY);
        Set<StreamType> snapshot = flow.blockedStreams();
        assertThrows(UnsupportedOperationException.class, () -> snapshot.add(StreamType.CONTROL));
        assertEquals(Set.of(StreamType.ENTITY), flow.blockedStreams());
        assertThrows(NullPointerException.class, () -> flow.blockStream(null));
        assertThrows(NullPointerException.class, () -> flow.isWritable(null));
        assertThrows(NullPointerException.class, () -> flow.unblockStream(null));
    }
}

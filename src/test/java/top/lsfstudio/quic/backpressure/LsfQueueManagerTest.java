package top.lsfstudio.quic.backpressure;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfQueueManagerTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;

    private static Frame frame(StreamType type, long seq, int payloadBytes) {
        byte[] payload = new byte[payloadBytes];
        Arrays.fill(payload, (byte) 0x41);
        return new Frame(FrameType.MINECRAFT_PACKET, 0, type, type.defaultPriority(), seq, 0, 0, payload);
    }

    private static int size(Frame frame) throws Exception {
        return FrameCodec.encode(frame, LIMITS).length;
    }

    @Test
    void queuesPerStreamInOrderAndReleasesBytesWhenPolled() throws Exception {
        LsfQueueManager queues = new LsfQueueManager(LIMITS, 1_000_000, 2_000_000);
        Frame control1 = frame(StreamType.CONTROL, 2, 10);
        Frame control2 = frame(StreamType.CONTROL, 3, 20);
        Frame bulk1 = frame(StreamType.BULK, 2, 100);
        assertEquals(LsfQueueManager.OfferResult.ACCEPTED, queues.offer(control1));
        assertEquals(LsfQueueManager.OfferResult.ACCEPTED, queues.offer(control2));
        assertEquals(LsfQueueManager.OfferResult.ACCEPTED, queues.offer(bulk1));

        int controlBytes = size(control1) + size(control2);
        int totalBytes = controlBytes + size(bulk1);
        assertEquals(2, queues.queuedFrames(StreamType.CONTROL));
        assertEquals(controlBytes, queues.queuedBytes(StreamType.CONTROL));
        assertEquals(totalBytes, queues.totalQueuedBytes());
        assertEquals(3, queues.totalQueuedFrames());
        assertEquals(size(control1), queues.headSize(StreamType.CONTROL));
        assertEquals(Map.of(StreamType.CONTROL, size(control1), StreamType.BULK, size(bulk1)), queues.headSizes());
        assertSame(control1, queues.peek(StreamType.CONTROL));
        assertEquals(0, queues.queuedFrames(StreamType.REALTIME));
        assertNull(queues.poll(StreamType.REALTIME));

        assertSame(control1, queues.poll(StreamType.CONTROL));
        assertEquals(size(control2), queues.queuedBytes(StreamType.CONTROL));
        assertEquals(1, queues.queuedFrames(StreamType.CONTROL));
        assertSame(control2, queues.poll(StreamType.CONTROL));
        assertNull(queues.poll(StreamType.CONTROL));
        assertEquals(0L, queues.queuedBytes(StreamType.CONTROL));
        assertEquals(size(bulk1), queues.totalQueuedBytes());
        assertEquals(1, queues.totalQueuedFrames());
        assertFalse(queues.isEmpty());
        assertSame(bulk1, queues.poll(StreamType.BULK));
        assertTrue(queues.isEmpty());
        assertEquals(0L, queues.totalQueuedBytes());
        assertTrue(queues.headSizes().isEmpty());
    }

    @Test
    void perStreamLimitRejectsWithoutMutatingThenFreesCapacityAfterPoll() throws Exception {
        Frame probe = frame(StreamType.REALTIME, 2, 200);
        int size = size(probe);
        int capacityFrames = 1000 / size;
        LsfQueueManager queues = new LsfQueueManager(LIMITS, 1000, 5000);
        for (int i = 0; i < capacityFrames; i++) {
            assertEquals(LsfQueueManager.OfferResult.ACCEPTED,
                    queues.offer(frame(StreamType.REALTIME, 2 + i, 200)));
        }
        long bytesBefore = queues.queuedBytes(StreamType.REALTIME);
        int framesBefore = queues.queuedFrames(StreamType.REALTIME);
        assertEquals(LsfQueueManager.OfferResult.REJECTED_STREAM_LIMIT,
                queues.offer(frame(StreamType.REALTIME, 100, 200)));
        assertEquals(bytesBefore, queues.queuedBytes(StreamType.REALTIME));
        assertEquals(framesBefore, queues.queuedFrames(StreamType.REALTIME));
        assertEquals(0, queues.queuedFrames(StreamType.CONTROL));

        assertTrue(queues.poll(StreamType.REALTIME) != null);
        assertEquals(LsfQueueManager.OfferResult.ACCEPTED, queues.offer(frame(StreamType.REALTIME, 101, 200)));
    }

    @Test
    void totalLimitRejectsAcrossStreamsAndTooLargeFrameIsRejectedOnEmptyQueue() throws Exception {
        int size = size(frame(StreamType.CONTROL, 2, 50));
        LsfQueueManager queues = new LsfQueueManager(LIMITS, size * 4, size * 5);
        for (int i = 0; i < 4; i++) {
            assertEquals(LsfQueueManager.OfferResult.ACCEPTED,
                    queues.offer(frame(StreamType.CONTROL, 2 + i, 50)));
        }
        assertEquals(LsfQueueManager.OfferResult.ACCEPTED, queues.offer(frame(StreamType.REALTIME, 2, 50)));
        long totalBefore = queues.totalQueuedBytes();
        // REALTIME has per-stream headroom but the shared total is full.
        assertEquals(LsfQueueManager.OfferResult.REJECTED_TOTAL_LIMIT,
                queues.offer(frame(StreamType.REALTIME, 3, 50)));
        assertEquals(totalBefore, queues.totalQueuedBytes());
        assertEquals(1, queues.queuedFrames(StreamType.REALTIME));
        assertTrue(queues.poll(StreamType.CONTROL) != null);
        assertEquals(LsfQueueManager.OfferResult.ACCEPTED, queues.offer(frame(StreamType.REALTIME, 3, 50)));

        LsfQueueManager tiny = new LsfQueueManager(LIMITS, 10, 20);
        assertEquals(LsfQueueManager.OfferResult.REJECTED_FRAME_TOO_LARGE,
                tiny.offer(frame(StreamType.CONTROL, 2, 50)));
        assertTrue(tiny.isEmpty());
    }

    @Test
    void clearStreamAndClearResetAllAccountingAndAgeIsAvailable() throws Exception {
        LsfQueueManager queues = new LsfQueueManager(LIMITS, 100_000, 200_000);
        queues.offer(frame(StreamType.CONTROL, 2, 10));
        queues.offer(frame(StreamType.CONTROL, 3, 10));
        queues.offer(frame(StreamType.ENTITY, 2, 30));
        assertTrue(queues.oldestAgeNanos(StreamType.CONTROL, System.nanoTime() + 1_000_000_000L) >= 1_000_000_000L);
        assertEquals(0L, queues.oldestAgeNanos(StreamType.REALTIME, System.nanoTime()));
        queues.clearStream(StreamType.CONTROL);
        assertEquals(0, queues.queuedFrames(StreamType.CONTROL));
        assertEquals(0L, queues.queuedBytes(StreamType.CONTROL));
        assertEquals(1, queues.totalQueuedFrames());
        assertEquals(queues.queuedBytes(StreamType.ENTITY), queues.totalQueuedBytes());
        queues.clear();
        assertTrue(queues.isEmpty());
        assertEquals(0L, queues.totalQueuedBytes());

        assertThrows(IllegalArgumentException.class, () -> new LsfQueueManager(LIMITS, 0, 10));
        assertThrows(IllegalArgumentException.class, () -> new LsfQueueManager(LIMITS, 100, 99));
        assertThrows(NullPointerException.class, () -> queues.offer(null));
    }
}

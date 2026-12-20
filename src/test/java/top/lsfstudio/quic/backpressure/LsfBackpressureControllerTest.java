package top.lsfstudio.quic.backpressure;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LsfBackpressureControllerTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;

    private static Frame frame(StreamType type, long seq, int payloadBytes) {
        byte[] payload = new byte[payloadBytes];
        Arrays.fill(payload, (byte) 0x42);
        return new Frame(FrameType.MINECRAFT_PACKET, 0, type, type.defaultPriority(), seq, 0, 0, payload);
    }

    private static int size(Frame frame) throws Exception {
        return FrameCodec.encode(frame, LIMITS).length;
    }

    @Test
    void acceptsUntilPerStreamSoftWatermarkThenDelaysUntilDrained() throws Exception {
        Frame sample = frame(StreamType.CONTROL, 2, 50);
        int one = size(sample);
        LsfQueueManager queues = new LsfQueueManager(LIMITS, one * 20, one * 100);
        LsfBackpressureController controller = new LsfBackpressureController(queues);
        assertEquals(LsfBackpressureController.Decision.ACCEPT, controller.evaluate(StreamType.CONTROL, one));
        assertEquals(LsfBackpressureController.Decision.ACCEPT, controller.evaluate(StreamType.CONTROL, 1));
        while (queues.queuedBytes(StreamType.CONTROL) < controller.perStreamHighWatermarkBytes()) {
            assertEquals(LsfQueueManager.OfferResult.ACCEPTED, queues.offer(frame(StreamType.CONTROL, 2, 50)));
        }
        assertEquals(LsfBackpressureController.Decision.DELAY, controller.evaluate(StreamType.CONTROL, 1),
                "a queue at/above the high watermark should request upstream delay, not drop");
        assertTrue(queues.queuedBytes(StreamType.CONTROL) < queues.perStreamLimitBytes());
        while (queues.queuedBytes(StreamType.CONTROL) >= controller.perStreamHighWatermarkBytes()) {
            queues.poll(StreamType.CONTROL);
        }
        assertEquals(LsfBackpressureController.Decision.ACCEPT, controller.evaluate(StreamType.CONTROL, 1));
    }

    @Test
    void totalWatermarkDelaysEvenWhenEveryStreamIsBelowItsOwnWatermark() throws Exception {
        int one = size(frame(StreamType.CONTROL, 2, 100));
        LsfQueueManager queues = new LsfQueueManager(LIMITS, one * 3, one * 4);
        LsfBackpressureController controller = new LsfBackpressureController(queues, 0.5);
        assertEquals(one * 3 / 2, controller.perStreamHighWatermarkBytes());
        assertEquals(one * 2, controller.totalHighWatermarkBytes());
        assertEquals(LsfQueueManager.OfferResult.ACCEPTED, queues.offer(frame(StreamType.CONTROL, 2, 100)));
        assertEquals(LsfQueueManager.OfferResult.ACCEPTED, queues.offer(frame(StreamType.REALTIME, 2, 100)));
        assertEquals(one, queues.queuedBytes(StreamType.CONTROL));
        assertEquals(LsfBackpressureController.Decision.DELAY, controller.evaluate(StreamType.CONTROL, 1),
                "total watermark is reached although each stream is below its per-stream watermark");
    }

    @Test
    void hardLimitViolationsReturnRejectWithoutEnqueueingAndWritabilityDelays() throws Exception {
        int one = size(frame(StreamType.BULK, 2, 100));
        LsfQueueManager queues = new LsfQueueManager(LIMITS, one * 3, one * 6);
        LsfBackpressureController controller = new LsfBackpressureController(queues);

        // A frame larger than the per-stream hard limit is rejected even with an empty queue.
        assertEquals(LsfBackpressureController.Decision.REJECT, controller.evaluate(StreamType.BULK, one * 3 + 1));
        assertTrue(queues.isEmpty());

        // Fill two frames directly, then a two-frame request would exceed the stream hard limit.
        assertEquals(LsfQueueManager.OfferResult.ACCEPTED, queues.offer(frame(StreamType.BULK, 2, 100)));
        assertEquals(LsfQueueManager.OfferResult.ACCEPTED, queues.offer(frame(StreamType.BULK, 3, 100)));
        long bulkBefore = queues.queuedBytes(StreamType.BULK);
        assertEquals(LsfBackpressureController.Decision.REJECT, controller.evaluate(StreamType.BULK, one * 2));
        assertEquals(bulkBefore, queues.queuedBytes(StreamType.BULK));

        // Same per-stream rule, but the projected shared total crosses the total hard limit.
        LsfQueueManager totalQueues = new LsfQueueManager(LIMITS, one * 4, one * 4);
        LsfBackpressureController totalController = new LsfBackpressureController(totalQueues);
        assertEquals(LsfQueueManager.OfferResult.ACCEPTED, totalQueues.offer(frame(StreamType.CONTROL, 2, 100)));
        assertEquals(LsfQueueManager.OfferResult.ACCEPTED, totalQueues.offer(frame(StreamType.REALTIME, 2, 100)));
        long totalBefore = totalQueues.totalQueuedBytes();
        assertEquals(LsfBackpressureController.Decision.REJECT, totalController.evaluate(StreamType.ENTITY, one * 2 + 1));
        assertEquals(totalBefore, totalQueues.totalQueuedBytes());
        assertEquals(0, totalQueues.queuedFrames(StreamType.ENTITY));

        // A non-writable connection pauses everything even with ample queue room.
        LsfQueueManager emptyQueues = new LsfQueueManager(LIMITS, one * 3, one * 6);
        LsfBackpressureController emptyController = new LsfBackpressureController(emptyQueues);
        assertEquals(LsfBackpressureController.Decision.ACCEPT, emptyController.evaluate(StreamType.BULK, 1));
        emptyController.setConnectionWritable(false);
        assertEquals(LsfBackpressureController.Decision.DELAY, emptyController.evaluate(StreamType.BULK, 1));
        assertTrue(emptyQueues.isEmpty());
        emptyController.setConnectionWritable(true);
        assertEquals(LsfBackpressureController.Decision.ACCEPT, emptyController.evaluate(StreamType.BULK, 1));

        assertThrows(IllegalArgumentException.class, () -> new LsfBackpressureController(queues, 0.0));
        assertThrows(IllegalArgumentException.class, () -> new LsfBackpressureController(queues, 1.0));
        assertThrows(IllegalArgumentException.class, () -> controller.evaluate(StreamType.BULK, 0));
    }
}
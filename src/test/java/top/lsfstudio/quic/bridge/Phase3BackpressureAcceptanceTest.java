package top.lsfstudio.quic.bridge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import top.lsfstudio.quic.backpressure.LsfSpillPolicy;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 3E backpressure cross-stream isolation acceptance: with the bounded spill valve enabled a
 * blocked BULK writer whose backlog has actually spilled does not block a later INTERACTION
 * operation packet; the operation is delivered intact, every BULK frame eventually arrives in
 * FIFO order, spill files are cleaned up and no frame is silently dropped. Existing
 * MultiStreamRelayTest cases remain the evidence for the default H1 high-watermark pause,
 * spill-disabled spill-on/off behavior, hard-limit fail-closed, watchdog and spill-quota pause.
 */
class Phase3BackpressureAcceptanceTest {
    private static final ProtocolLimits SMALL = new ProtocolLimits(1024, 1000, 4096, 2400L, 1200L, 250L);

    private static Frame bulkFrame(long sequence, int marker) {
        byte[] payload = new byte[200];
        payload[0] = (byte) marker;
        payload[1] = (byte) (marker >>> 8);
        for (int i = 2; i < payload.length; i++) {
            payload[i] = (byte) (marker * 17 + i);
        }
        return new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK, StreamType.BULK.defaultPriority(),
                sequence, 0L, 0, payload);
    }

    private static Frame interactionOperation(long sequence, int marker) {
        byte[] payload = new byte[]{0x36, (byte) marker, (byte) (marker * 3), (byte) (marker * 7), 0x01, 0x02};
        return new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.INTERACTION,
                StreamType.INTERACTION.defaultPriority(), sequence, 0L, 0x36, payload);
    }

    @Test
    @Timeout(40)
    void spillEnabledBulkBacklogDeliversLaterInteractionOperationIntactWithoutLoss(@TempDir Path spillDir) throws Exception {
        try (Phase3RelayHarness h = new Phase3RelayHarness(SMALL)) {
            h.releaseAllOutputs();
            CountDownLatch bulkBlocked = h.outputs.get(StreamType.BULK).blockWrites();
            AtomicReference<MultiStreamRelay.SpillMetrics> latest =
                    new AtomicReference<>(MultiStreamRelay.SpillMetrics.disabled());
            ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "phase3-spill-operation-pump");
                thread.setDaemon(true);
                return thread;
            });
            try {
                Future<Boolean> result = executor.submit(() -> MultiStreamRelay.pump(
                        h.localRelay, h.readers, h.pumpOutputs, SMALL, h.abortAction(), "phase3-spill-operation",
                        Duration.ofSeconds(30), LsfSpillPolicy.enabled(spillDir, 64 * 1024, 128 * 1024),
                        latest::set, null));
                OutputStream localOut = h.localPeer.getOutputStream();
                int bulkFrames = 40;
                for (int i = 0; i < bulkFrames; i++) {
                    localOut.write(h.encode(bulkFrame(2L + i, i)));
                }
                localOut.flush();
                assertTrue(bulkBlocked.await(5, TimeUnit.SECONDS), "BULK writer must block on its first write");

                Frame operation = interactionOperation(2L, 0x5A);
                localOut.write(h.encode(operation));
                localOut.flush();
                assertTrue(h.outputs.get(StreamType.INTERACTION).awaitFrames(1, 10000),
                        "INTERACTION operation behind a spilled BULK backlog must still be delivered");
                assertEquals(0, h.outputs.get(StreamType.BULK).frameCount(), "BULK writer is still blocked");
                assertFalse(result.isDone(), "bounded spill must keep the session alive while BULK is blocked");
                assertFalse(h.remoteAborted.get());
                List<Frame> operationFrames = h.outputs.get(StreamType.INTERACTION).decodedFrames(SMALL);
                assertEquals(1, operationFrames.size());
                assertEquals(operation, operationFrames.get(0),
                        "operation payload/sequence/dependency must arrive intact and in order");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (latest.get().appendedFrames() == 0L && System.nanoTime() < deadline) {
                    Thread.sleep(5);
                }
                assertTrue(latest.get().enabled());
                assertTrue(latest.get().appendedFrames() > 0L,
                        "the BULK backlog must have actually entered the bounded spill files: " + latest.get());
                assertTrue(latest.get().pendingFrames() > 0L || latest.get().deliveredFrames() > 0L,
                        "spill observer must report pending/delivered spill records: " + latest.get());

                h.outputs.get(StreamType.BULK).releaseAll();
                h.localPeer.shutdownOutput();
                h.closeRemoteWriters();
                assertFalse(result.get(15, TimeUnit.SECONDS), "clean teardown after spill drain");
                assertFalse(h.remoteAborted.get());
                List<Frame> bulkReceived = h.outputs.get(StreamType.BULK).decodedFrames(SMALL);
                assertEquals(bulkFrames, bulkReceived.size(), "no BULK frame may be lost or duplicated");
                for (int i = 0; i < bulkFrames; i++) {
                    Frame got = bulkReceived.get(i);
                    assertEquals(2L + i, got.sequence(), "spill/refill preserves BULK FIFO sequence");
                    assertArrayEquals(bulkFrame(2L + i, i).payload(), got.payload());
                }
                assertEquals(bulkFrames, h.outputs.get(StreamType.BULK).frameCount());
                assertEquals(1, h.outputs.get(StreamType.INTERACTION).frameCount());
                assertEquals(0L, latest.get().pendingBytes(), "all spilled bytes were delivered before exit");
                try (var entries = Files.list(spillDir)) {
                    assertEquals(0L, entries.count(), "bounded spill files must be cleaned after clean exit");
                }
            } finally {
                h.outputs.get(StreamType.BULK).releaseAll();
                executor.shutdownNow();
            }
        }
    }

}

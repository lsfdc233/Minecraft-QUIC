package top.lsfstudio.quic.bridge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import top.lsfstudio.quic.backpressure.LsfSpillPolicy;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.scheduler.LsfSchedulingPolicy;

import java.io.OutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 3A/3E relay-level deterministic acceptance tests for WDRR admission and cross-stream
 * backpressure isolation. These tests drive the real {@link MultiStreamRelay} scheduler thread,
 * queues, mailboxes and per-stream writer threads through a real loopback local socket pair; the
 * per-stream QUIC outputs are replaced by gated in-memory recording outputs so writer progress is
 * deterministic. This is scheduler/mailbox admission evidence, NOT network-level WDRR or Kwik
 * congestion evidence.
 */
class Phase3WdrrRelayAcceptanceTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;
    /** With default baseQuantumBytes=256, this payload length produces a 2560-byte Frame wire image. */
    private static final int PAYLOAD_LENGTH = 2542;
    private static final int FRAME_BYTES = 2560;

    private static Frame weightedFrame(StreamType type, long sequence, int marker) {
        byte[] payload = new byte[PAYLOAD_LENGTH];
        payload[0] = (byte) type.ordinal();
        payload[1] = (byte) marker;
        payload[2] = (byte) (marker >>> 8);
        for (int i = 3; i < payload.length; i++) {
            payload[i] = (byte) (marker * 31 + i * 7);
        }
        return new Frame(FrameType.MINECRAFT_PACKET, 0, type, type.defaultPriority(), sequence, 0L, 0, payload);
    }

    private static List<MultiStreamRelay.SchedulerHandoff> snapshot(List<MultiStreamRelay.SchedulerHandoff> handoffs) {
        synchronized (handoffs) {
            return new ArrayList<>(handoffs);
        }
    }

    private static boolean allHaveFrames(Phase3RelayHarness harness, int framesPerStream) {
        for (StreamType type : StreamType.values()) {
            if (harness.outputs.get(type).frameCount() != framesPerStream) {
                return false;
            }
        }
        return true;
    }

    private static boolean awaitCondition(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(5);
        }
        return condition.getAsBoolean();
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static ExecutorService pumpExecutor(String name) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    private static void assertStreamFrames(Phase3RelayHarness harness, StreamType type, int framesPerStream) throws Exception {
        List<Frame> frames = harness.outputs.get(type).decodedFrames(LIMITS);
        assertEquals(framesPerStream, frames.size(), "writer frame count for " + type);
        for (int i = 0; i < framesPerStream; i++) {
            Frame got = frames.get(i);
            assertEquals(FrameType.MINECRAFT_PACKET, got.frameType());
            assertEquals(type, got.streamType());
            assertEquals(type.defaultPriority(), got.priority());
            assertEquals(2L + i, got.sequence(), "per-stream FIFO sequence for " + type);
            assertEquals(Frame.DEPENDENCY_NONE, got.dependency());
            assertArrayEquals(weightedFrame(type, 2L + i, i).payload(), got.payload(), "payload for " + type + " #" + i);
        }
    }

    @Test
    @Timeout(40)
    void relaySchedulerAdmitsExactWeightedRoundsWhenWritersKeepUp() throws Exception {
        try (Phase3RelayHarness h = new Phase3RelayHarness()) {
            int framesPerStream = 40;
            int totalFrames = framesPerStream * StreamType.values().length; // 200
            List<MultiStreamRelay.SchedulerHandoff> handoffs = Collections.synchronizedList(new ArrayList<>());
            List<StreamType> writerOrder = Collections.synchronizedList(new ArrayList<>());
            BlockingQueue<MultiStreamRelay.WriterCompletion> completions = new LinkedBlockingQueue<>();
            CountDownLatch uploadEof = new CountDownLatch(1);
            AtomicReference<Throwable> observerFailure = new AtomicReference<>();
            MultiStreamRelay.RelayProgressObserver observer = new MultiStreamRelay.RelayProgressObserver() {
                @Override
                public void onSchedulerReady() {
                    awaitUninterruptibly(uploadEof); // hold the first decision until all five queues are loaded
                }

                @Override
                public void onUploadEof() {
                    uploadEof.countDown();
                }

                @Override
                public void onSchedulerHandoff(MultiStreamRelay.SchedulerHandoff handoff) {
                    handoffs.add(handoff);
                    // Fixed writer behavior: exactly one frame may be written per scheduler handoff.
                    h.outputs.get(handoff.stream()).allowWrites(1);
                    try {
                        MultiStreamRelay.WriterCompletion completion = completions.poll(10, TimeUnit.SECONDS);
                        if (completion == null) {
                            observerFailure.compareAndSet(null, new AssertionError("writer did not complete after " + handoff));
                            return;
                        }
                        if (completion.stream() != handoff.stream()) {
                            observerFailure.compareAndSet(null, new AssertionError(
                                    "writer completion " + completion + " does not match handoff " + handoff));
                        }
                        if (completion.mailboxFramesAfter() != 0) {
                            observerFailure.compareAndSet(null, new AssertionError(
                                    "mailbox must be drained before the next step: " + completion));
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        observerFailure.compareAndSet(null, e);
                    }
                }

                @Override
                public void onWriterCompleted(MultiStreamRelay.WriterCompletion completion) {
                    writerOrder.add(completion.stream());
                    completions.add(completion);
                }
            };
            ExecutorService executor = pumpExecutor("phase3-wdrr-weighted-pump");
            try {
                Future<Boolean> result = executor.submit(() -> MultiStreamRelay.pump(
                        h.localRelay, h.readers, h.pumpOutputs, LIMITS, h.abortAction(),
                        "phase3-wdrr-weighted", Duration.ofSeconds(30), LsfSpillPolicy.disabled(), null, observer));
                OutputStream localOut = h.localPeer.getOutputStream();
                for (int i = 0; i < framesPerStream; i++) {
                    for (StreamType type : StreamType.values()) {
                        Frame frame = weightedFrame(type, 2L + i, i);
                        byte[] wire = h.encode(frame);
                        assertEquals(FRAME_BYTES, wire.length,
                                "frame wire size must equal one WDRR base quantum (256 bytes x 10) for exact windows: " + type);
                        localOut.write(wire);
                    }
                }
                localOut.flush();
                h.localPeer.shutdownOutput();
                assertTrue(uploadEof.await(10, TimeUnit.SECONDS),
                        "upload must read all local frames while the scheduler waits at its ready gate");
                assertTrue(awaitCondition(() -> observerFailure.get() != null
                                || (handoffs.size() == totalFrames && writerOrder.size() == totalFrames
                                        && allHaveFrames(h, framesPerStream)), 25000),
                        "expected " + totalFrames + " deterministic handoffs/writes, got handoffs=" + handoffs.size());
                assertNull(observerFailure.get(), "observer detected a scheduler/writer mismatch");

                List<MultiStreamRelay.SchedulerHandoff> snapshot = snapshot(handoffs);
                assertEquals(totalFrames, snapshot.size());
                assertEquals(totalFrames, writerOrder.size(), "every handoff must be consumed by its stream writer");
                for (int i = 0; i < totalFrames; i++) {
                    assertEquals(snapshot.get(i).stream(), writerOrder.get(i),
                            "with one-write-per-handoff gating the writer completion order equals handoff order at " + i);
                    assertEquals(FRAME_BYTES, snapshot.get(i).frameBytes(), "uniform frame size at handoff " + i);
                    assertEquals(1, snapshot.get(i).mailboxFramesAfter(), "stepwise mailbox depth at handoff " + i);
                }

                LsfSchedulingPolicy policy = LsfSchedulingPolicy.initial();
                assertEquals(256L, policy.baseQuantumBytes());
                int[] expectedOrder = {StreamType.CONTROL.ordinal(), StreamType.REALTIME.ordinal(),
                        StreamType.INTERACTION.ordinal(), StreamType.ENTITY.ordinal(), StreamType.BULK.ordinal()};
                for (int round = 0; round < 2; round++) {
                    int at = round * 28;
                    Map<StreamType, Long> windowBytes = new EnumMap<>(StreamType.class);
                    for (StreamType type : StreamType.values()) {
                        windowBytes.put(type, 0L);
                    }
                    for (int streamIndex : expectedOrder) {
                        StreamType type = StreamType.values()[streamIndex];
                        long quantum = policy.quantumBytes(type); // weight x 256
                        int expectedFrames = Math.toIntExact(quantum / FRAME_BYTES);
                        for (int k = 0; k < expectedFrames; k++, at++) {
                            MultiStreamRelay.SchedulerHandoff handoff = snapshot.get(at);
                            assertEquals(type, handoff.stream(), "round " + round + " handoff " + at);
                            windowBytes.put(type, windowBytes.get(type) + handoff.frameBytes());
                        }
                    }
                    assertEquals(28, at - round * 28, "one WDRR round accounts for 28 handoffs");
                    // Per-round byte windows are the policy quanta, so their ratios are 100:80:60:30:10.
                    long totalWindowBytes = 0L;
                    for (StreamType type : StreamType.values()) {
                        assertEquals(policy.quantumBytes(type), (long) windowBytes.get(type),
                                "round " + round + " scheduled bytes for " + type);
                        totalWindowBytes += windowBytes.get(type);
                    }
                    assertEquals(71_680L, totalWindowBytes, "sum of the five Phase 3 initial quanta");
                    assertEquals(25_600L, (long) windowBytes.get(StreamType.CONTROL));
                    assertEquals(20_480L, (long) windowBytes.get(StreamType.REALTIME));
                    assertEquals(15_360L, (long) windowBytes.get(StreamType.INTERACTION));
                    assertEquals(7_680L, (long) windowBytes.get(StreamType.ENTITY));
                    assertEquals(2_560L, (long) windowBytes.get(StreamType.BULK));
                    // The 28-frame round repeats identically: high weights get more opportunities,
                    // and the lowest-weight BULK stream is scheduled once every round (no starvation).
                }
                assertEquals(StreamType.CONTROL, snapshot.get(0).stream());
                assertEquals(StreamType.BULK, snapshot.get(27).stream());
                assertEquals(StreamType.CONTROL, snapshot.get(28).stream());
                assertEquals(StreamType.BULK, snapshot.get(55).stream());
                for (int i = 0; i < 2; i++) {
                    List<String> expected = new ArrayList<>();
                    for (int k = 0; k < 10; k++) expected.add("CONTROL");
                    for (int k = 0; k < 8; k++) expected.add("REALTIME");
                    for (int k = 0; k < 6; k++) expected.add("INTERACTION");
                    for (int k = 0; k < 3; k++) expected.add("ENTITY");
                    expected.add("BULK");
                    for (int k = 0; k < expected.size(); k++) {
                        assertEquals(expected.get(k), snapshot.get(i * 28 + k).stream().name());
                    }
                }

                for (StreamType type : StreamType.values()) {
                    assertEquals(framesPerStream, snapshot.stream().filter(x -> x.stream() == type).count());
                    assertStreamFrames(h, type, framesPerStream);
                }
                h.closeRemoteWriters();
                assertFalse(result.get(10, TimeUnit.SECONDS), "clean teardown after deterministic weighted drain");
                assertFalse(h.remoteAborted.get(), "no failure/abort expected");
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(35)
    void fullyBlockedWritersAdmitFourPerStreamByMailboxCapNotByWeight() throws Exception {
        try (Phase3RelayHarness h = new Phase3RelayHarness()) {
            int framesPerStream = 8;
            int totalFrames = framesPerStream * StreamType.values().length; // 40
            List<MultiStreamRelay.SchedulerHandoff> handoffs = Collections.synchronizedList(new ArrayList<>());
            CountDownLatch uploadEof = new CountDownLatch(1);
            MultiStreamRelay.RelayProgressObserver observer = new MultiStreamRelay.RelayProgressObserver() {
                @Override
                public void onSchedulerReady() {
                    awaitUninterruptibly(uploadEof); // all five queues loaded before the first round
                }

                @Override
                public void onUploadEof() {
                    uploadEof.countDown();
                }

                @Override
                public void onSchedulerHandoff(MultiStreamRelay.SchedulerHandoff handoff) {
                    handoffs.add(handoff);
                }
            };
            ExecutorService executor = pumpExecutor("phase3-wdrr-blocked-pump");
            try {
                Future<Boolean> result = executor.submit(() -> MultiStreamRelay.pump(
                        h.localRelay, h.readers, h.pumpOutputs, LIMITS, h.abortAction(),
                        "phase3-wdrr-blocked", Duration.ofSeconds(30), LsfSpillPolicy.disabled(), null, observer));
                OutputStream localOut = h.localPeer.getOutputStream();
                for (int i = 0; i < framesPerStream; i++) {
                    for (StreamType type : StreamType.values()) {
                        localOut.write(h.encode(weightedFrame(type, 2L + i, i)));
                    }
                }
                localOut.flush();
                h.localPeer.shutdownOutput();
                assertTrue(uploadEof.await(10, TimeUnit.SECONDS), "upload must fill the queues while every writer is blocked");
                assertTrue(awaitCondition(() -> handoffs.size() >= 20, 10000),
                        "scheduler must fill all five 4-frame mailboxes and then stop: got " + handoffs.size());
                List<MultiStreamRelay.SchedulerHandoff> first20 = snapshot(handoffs);
                assertEquals(20, first20.size(), "no 21st handoff can proceed while every mailbox is full");
                // Exact deterministic admission sequence with every writer blocked. CONTROL/REALTIME/
                // INTERACTION/BULK simply fill their 4-frame mailboxes in stream order. ENTITY reaches
                // its round deficit zero after 3 frames, so the zero-deficit BULK cursor step and the
                // next-round budget allow BULK's 1st frame before ENTITY's 4th; the mailbox cap still
                // stops every stream at exactly 4 admissions.
                StreamType[] blockedOrder = {StreamType.CONTROL, StreamType.CONTROL, StreamType.CONTROL, StreamType.CONTROL,
                        StreamType.REALTIME, StreamType.REALTIME, StreamType.REALTIME, StreamType.REALTIME,
                        StreamType.INTERACTION, StreamType.INTERACTION, StreamType.INTERACTION, StreamType.INTERACTION,
                        StreamType.ENTITY, StreamType.ENTITY, StreamType.ENTITY, StreamType.BULK,
                        StreamType.ENTITY, StreamType.BULK, StreamType.BULK, StreamType.BULK};
                int[] blockedMailboxDepth = {1, 2, 3, 4, 1, 2, 3, 4, 1, 2, 3, 4, 1, 2, 3, 1, 4, 2, 3, 4};
                for (int i = 0; i < 20; i++) {
                    MultiStreamRelay.SchedulerHandoff handoff = first20.get(i);
                    assertEquals(blockedOrder[i], handoff.stream(), "blocked-writer admission at " + i);
                    assertEquals(FRAME_BYTES, handoff.frameBytes());
                    assertEquals(blockedMailboxDepth[i], handoff.mailboxFramesAfter(), "mailbox depth after admission at " + i);
                }
                for (StreamType type : StreamType.values()) {
                    assertEquals(4L, first20.stream().filter(x -> x.stream() == type).count(),
                            "all-blocked admission is capped equally at 4 frames per stream, not weighted: " + type);
                    assertEquals(0, h.outputs.get(type).frameCount(), "no blocked writer may have completed a frame");
                }
                // Boundary evidence: a weighted 28-frame window would be 10/8/6/3/1; with all
                // writers blocked the 4-frame mailbox cap instead yields 4/4/4/4/4 admissions.
                assertFalse(result.isDone(), "blocked writers alone must not end the session below the high watermark");
                assertFalse(h.remoteAborted.get());

                h.releaseAllOutputs();
                assertTrue(awaitCondition(() -> handoffs.size() == totalFrames && allHaveFrames(h, framesPerStream), 20000),
                        "after releasing writers all 40 frames must drain; handoffs=" + handoffs.size());
                h.closeRemoteWriters();
                assertFalse(result.get(10, TimeUnit.SECONDS), "clean teardown after blocked-writer admission");
                assertFalse(h.remoteAborted.get());
                for (StreamType type : StreamType.values()) {
                    assertEquals(framesPerStream, snapshot(handoffs).stream().filter(x -> x.stream() == type).count());
                    assertStreamFrames(h, type, framesPerStream);
                }
            } finally {
                h.releaseAllOutputs();
                executor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(35)
    void blockedControlWriterDoesNotStopLowerStreamsWhileBelowHighWatermark() throws Exception {
        try (Phase3RelayHarness h = new Phase3RelayHarness()) {
            h.releaseAllOutputs();
            CountDownLatch controlBlocked = h.outputs.get(StreamType.CONTROL).blockWrites();
            List<MultiStreamRelay.SchedulerHandoff> handoffs = Collections.synchronizedList(new ArrayList<>());
            MultiStreamRelay.RelayProgressObserver observer = new MultiStreamRelay.RelayProgressObserver() {
                @Override
                public void onSchedulerHandoff(MultiStreamRelay.SchedulerHandoff handoff) {
                    handoffs.add(handoff);
                }
            };
            ExecutorService executor = pumpExecutor("phase3-wdrr-control-blocked-pump");
            try {
                Future<Boolean> result = executor.submit(() -> MultiStreamRelay.pump(
                        h.localRelay, h.readers, h.pumpOutputs, LIMITS, h.abortAction(),
                        "phase3-wdrr-control-blocked", Duration.ofSeconds(30), LsfSpillPolicy.disabled(), null, observer));
                OutputStream localOut = h.localPeer.getOutputStream();
                for (int i = 0; i < 6; i++) {
                    localOut.write(h.encode(weightedFrame(StreamType.CONTROL, 2L + i, i)));
                }
                localOut.flush();
                assertTrue(controlBlocked.await(5, TimeUnit.SECONDS), "CONTROL writer must block inside write");
                for (StreamType type : new StreamType[]{StreamType.REALTIME, StreamType.INTERACTION,
                        StreamType.ENTITY, StreamType.BULK}) {
                    for (int i = 0; i < 10; i++) {
                        localOut.write(h.encode(weightedFrame(type, 2L + i, i)));
                    }
                }
                localOut.flush();
                h.localPeer.shutdownOutput();
                for (StreamType type : new StreamType[]{StreamType.REALTIME, StreamType.INTERACTION,
                        StreamType.ENTITY, StreamType.BULK}) {
                    assertTrue(h.outputs.get(type).awaitFrames(10, 10000),
                            "lower stream " + type + " must drain while CONTROL writer is blocked");
                }
                assertEquals(0, h.outputs.get(StreamType.CONTROL).frameCount(), "blocked CONTROL wrote nothing yet");
                long controlHandoffs = snapshot(handoffs).stream().filter(x -> x.stream() == StreamType.CONTROL).count();
                assertEquals(4L, controlHandoffs,
                        "CONTROL admission must stop at its 4-frame mailbox while the writer is blocked");
                assertFalse(result.isDone(), "a blocked high-weight writer must not end a healthy session");
                assertFalse(h.remoteAborted.get());
                h.outputs.get(StreamType.CONTROL).releaseAll();
                assertTrue(awaitCondition(() -> handoffs.size() == 46 && h.outputs.get(StreamType.CONTROL).frameCount() == 6, 15000),
                        "all 46 frames must drain after CONTROL is released; handoffs=" + handoffs.size());
                h.closeRemoteWriters();
                assertFalse(result.get(10, TimeUnit.SECONDS), "clean teardown after CONTROL release");
                assertFalse(h.remoteAborted.get());
                assertStreamFrames(h, StreamType.CONTROL, 6);
                for (StreamType type : new StreamType[]{StreamType.REALTIME, StreamType.INTERACTION,
                        StreamType.ENTITY, StreamType.BULK}) {
                    assertStreamFrames(h, type, 10);
                }
            } finally {
                h.outputs.get(StreamType.CONTROL).releaseAll();
                executor.shutdownNow();
            }
        }
    }
}

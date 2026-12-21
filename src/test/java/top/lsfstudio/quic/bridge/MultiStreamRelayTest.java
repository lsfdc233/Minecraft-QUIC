package top.lsfstudio.quic.bridge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import top.lsfstudio.quic.backpressure.LsfSpillPolicy;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure-Java relay tests using piped remote streams and a loopback socket pair. */
class MultiStreamRelayTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;

    private static class Fixture implements AutoCloseable {
        final ServerSocket serverSocket;
        final Socket localPeer;
        final Socket localRelay;
        final EnumMap<StreamType, FrameInputStream> readers = new EnumMap<>(StreamType.class);
        final EnumMap<StreamType, OutputStream> relayOutputs = new EnumMap<>(StreamType.class);
        final EnumMap<StreamType, PipedOutputStream> remoteWriters = new EnumMap<>(StreamType.class);
        final EnumMap<StreamType, PipedInputStream> peerInputs = new EnumMap<>(StreamType.class);
        final AtomicBoolean remoteAborted = new AtomicBoolean(false);
        final CountDownLatch abortLatch = new CountDownLatch(1);

        Fixture() throws IOException {
            this(LIMITS);
        }

        Fixture(ProtocolLimits limits) throws IOException {
            serverSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            localPeer = new Socket("127.0.0.1", serverSocket.getLocalPort());
            localRelay = serverSocket.accept();
            for (StreamType type : StreamType.values()) {
                PipedInputStream readerIn = new PipedInputStream(64 * 1024);
                PipedOutputStream remoteWriter = new PipedOutputStream(readerIn);
                remoteWriters.put(type, remoteWriter);
                readers.put(type, new FrameInputStream(readerIn, limits));

                PipedInputStream peerIn = new PipedInputStream(64 * 1024);
                PipedOutputStream relayOut = new PipedOutputStream(peerIn);
                peerInputs.put(type, peerIn);
                relayOutputs.put(type, relayOut);
            }
        }

        Runnable abortAction() {
            return () -> {
                remoteAborted.set(true);
                abortLatch.countDown();
                // Simulate remote connection close waking all frame readers.
                for (PipedOutputStream writer : remoteWriters.values()) {
                    try {
                        writer.close();
                    } catch (IOException ignored) {
                    }
                }
            };
        }

        @Override
        public void close() {
            for (PipedOutputStream writer : remoteWriters.values()) {
                try { writer.close(); } catch (IOException ignored) { }
            }
            for (OutputStream writer : relayOutputs.values()) {
                try { writer.close(); } catch (IOException ignored) { }
            }
            for (PipedInputStream in : peerInputs.values()) {
                try { in.close(); } catch (IOException ignored) { }
            }
            try { localPeer.close(); } catch (IOException ignored) { }
            try { localRelay.close(); } catch (IOException ignored) { }
            try { serverSocket.close(); } catch (IOException ignored) { }
        }
    }

    @Test
    @Timeout(20)
    void blockedBulkWriterDoesNotPreventRealtimeFramesFromBeingSent() throws Exception {
        try (Fixture fixture = new Fixture()) {
            CountDownLatch bulkWriteEntered = new CountDownLatch(1);
            CountDownLatch releaseBulk = new CountDownLatch(1);
            OutputStream originalBulk = fixture.relayOutputs.get(StreamType.BULK);
            fixture.relayOutputs.put(StreamType.BULK, new OutputStream() {
                private final AtomicBoolean firstWrite = new AtomicBoolean(true);

                @Override
                public void write(int b) throws IOException {
                    write(new byte[]{(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (firstWrite.compareAndSet(true, false)) {
                        bulkWriteEntered.countDown();
                        try {
                            releaseBulk.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("interrupted while simulating blocked BULK writer", e);
                        }
                    }
                    originalBulk.write(bytes, offset, length);
                }

                @Override
                public void flush() throws IOException {
                    originalBulk.flush();
                }

                @Override
                public void close() throws IOException {
                    originalBulk.close();
                }
            });

            ExecutorService pumpExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "relay-test-pump-caller-hol");
                thread.setDaemon(true);
                return thread;
            });
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, LIMITS,
                        fixture.abortAction(), "relay-test-hol"));
                OutputStream localOut = fixture.localPeer.getOutputStream();
                Frame bulkFrame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK,
                        StreamType.BULK.defaultPriority(), 2L, 0L, 0, new byte[]{1, 2, 3, 4});
                byte[] bulkBytes = FrameCodec.encode(bulkFrame, LIMITS);
                // Six BULK frames are enough to occupy the 4-frame writer mailbox and leave
                // queued BULK work while the first write is blocked (flow-block path).
                for (int i = 0; i < 6; i++) {
                    localOut.write(bulkBytes);
                }
                localOut.flush();
                assertTrue(bulkWriteEntered.await(5, TimeUnit.SECONDS),
                        "BULK writer must reach the blocking output before we send REALTIME");
                Thread.sleep(200); // let the scheduler fill/mark the BULK mailbox flow-blocked

                byte[] realtimePayload = new byte[]{9, 8, 7, 6, 5};
                Frame realtimeFrame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.REALTIME,
                        StreamType.REALTIME.defaultPriority(), 2L, 0L, 0, realtimePayload);
                localOut.write(FrameCodec.encode(realtimeFrame, LIMITS));
                localOut.flush();

                // With a single blocking upload thread, this byte could never be read while BULK.write blocks.
                PipedInputStream realtimePeerIn = fixture.peerInputs.get(StreamType.REALTIME);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (realtimePeerIn.available() <= 0 && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertTrue(realtimePeerIn.available() > 0,
                        "REALTIME must be written by its own writer while BULK is blocked");
                FrameInputStream realtimeInput = new FrameInputStream(realtimePeerIn, LIMITS);
                Frame received = realtimeInput.readFrame();
                assertNotNull(received);
                assertEquals(StreamType.REALTIME, received.streamType());
                assertArrayEquals(realtimePayload, received.payload());
                assertFalse(result.isDone(), "blocked BULK writer should not kill a healthy session");
                assertFalse(fixture.remoteAborted.get());

                // Queue another REALTIME frame and close the local input while BULK is still blocked.
                // The relay must not exit writers or FIN early while queued/mailed work remains.
                byte[] secondRealtimePayload = new byte[]{3, 2, 1};
                Frame secondRealtime = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.REALTIME,
                        StreamType.REALTIME.defaultPriority(), 3L, 0L, 0, secondRealtimePayload);
                localOut.write(FrameCodec.encode(secondRealtime, LIMITS));
                localOut.flush();
                fixture.localPeer.shutdownOutput();
                Thread.sleep(100);
                releaseBulk.countDown();
                long secondDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (realtimePeerIn.available() <= 0 && System.nanoTime() < secondDeadline) {
                    Thread.sleep(10);
                }
                assertTrue(realtimePeerIn.available() > 0,
                        "a REALTIME frame queued before local EOF must still be written after BULK unblocks");
                Frame secondReceived = realtimeInput.readFrame();
                assertNotNull(secondReceived);
                assertEquals(StreamType.REALTIME, secondReceived.streamType());
                assertArrayEquals(secondRealtimePayload, secondReceived.payload());

                for (PipedOutputStream remoteWriter : fixture.remoteWriters.values()) {
                    remoteWriter.close();
                }
                assertFalse(result.get(5, TimeUnit.SECONDS), "clean teardown should remain clean after queued sends");
            } finally {
                releaseBulk.countDown();
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(25)
    void highWatermarkPausesAllUploadUntilBlockedBulkWriterDrains() throws Exception {
        // Small custom limits exercise the relay's high-water pause/resume path (review H1/H3).
        ProtocolLimits small = new ProtocolLimits(1024, 1000, 4096, 2400L, 1200L, 250L);
        try (Fixture fixture = new Fixture(small)) {
            CountDownLatch bulkWriteEntered = new CountDownLatch(1);
            CountDownLatch releaseBulk = new CountDownLatch(1);
            OutputStream originalBulk = fixture.relayOutputs.get(StreamType.BULK);
            fixture.relayOutputs.put(StreamType.BULK, new OutputStream() {
                private final AtomicBoolean firstWrite = new AtomicBoolean(true);

                @Override
                public void write(int b) throws IOException {
                    write(new byte[]{(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (firstWrite.compareAndSet(true, false)) {
                        bulkWriteEntered.countDown();
                        try {
                            releaseBulk.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("interrupted while simulating blocked BULK writer", e);
                        }
                    }
                    originalBulk.write(bytes, offset, length);
                }

                @Override
                public void flush() throws IOException {
                    originalBulk.flush();
                }

                @Override
                public void close() throws IOException {
                    originalBulk.close();
                }
            });

            ExecutorService pumpExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "relay-test-pump-caller-highwater");
                thread.setDaemon(true);
                return thread;
            });
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, small,
                        fixture.abortAction(), "relay-test-highwater"));
                OutputStream localOut = fixture.localPeer.getOutputStream();
                Frame bulkFrame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK,
                        StreamType.BULK.defaultPriority(), 2L, 0L, 0, new byte[200]);
                byte[] bulkBytes = FrameCodec.encode(bulkFrame, small);
                for (int i = 0; i < 40; i++) {
                    localOut.write(bulkBytes);
                }
                // Put a REALTIME frame after the BULK backlog in the local TCP stream.
                Frame realtimeFrame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.REALTIME,
                        StreamType.REALTIME.defaultPriority(), 2L, 0L, 0, new byte[]{7, 7, 7});
                localOut.write(FrameCodec.encode(realtimeFrame, small));
                localOut.flush();
                assertTrue(bulkWriteEntered.await(5, TimeUnit.SECONDS));
                // With the BULK writer stuck, the per-stream queue reaches its 75% high watermark
                // (900 bytes for a 1200-byte limit) and the single upload reader must pause.
                PipedInputStream realtimePeerIn = fixture.peerInputs.get(StreamType.REALTIME);
                Thread.sleep(700);
                assertEquals(0, realtimePeerIn.available(),
                        "REALTIME must wait once the blocked BULK backlog reaches the stream high watermark");
                releaseBulk.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (realtimePeerIn.available() <= 0 && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                }
                assertEquals(StreamType.REALTIME,
                        new FrameInputStream(realtimePeerIn, small).readFrame().streamType(),
                        "after BULK drains below the high watermark, upload must resume and deliver REALTIME");
                fixture.localPeer.shutdownOutput();
                for (PipedOutputStream remoteWriter : fixture.remoteWriters.values()) {
                    remoteWriter.close();
                }
                assertFalse(result.get(10, TimeUnit.SECONDS));
            } finally {
                releaseBulk.countDown();
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void stalledWriterTimesOutFailsSessionAndInvokesRemoteAbort() throws Exception {
        try (Fixture fixture = new Fixture()) {
            CountDownLatch writeEntered = new CountDownLatch(1);
            CountDownLatch releaseWrite = new CountDownLatch(1);
            OutputStream originalBulk = fixture.relayOutputs.get(StreamType.BULK);
            fixture.relayOutputs.put(StreamType.BULK, new OutputStream() {
                private final AtomicBoolean firstWrite = new AtomicBoolean(true);

                @Override
                public void write(int b) throws IOException {
                    write(new byte[]{(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (firstWrite.compareAndSet(true, false)) {
                        writeEntered.countDown();
                        try {
                            releaseWrite.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("interrupted stalled writer", e);
                        }
                    }
                    originalBulk.write(bytes, offset, length);
                }

                @Override
                public void flush() throws IOException {
                    originalBulk.flush();
                }

                @Override
                public void close() throws IOException {
                    originalBulk.close();
                }
            });
            Runnable baseAbort = fixture.abortAction();
            Runnable abortUnblockingWriter = () -> {
                releaseWrite.countDown(); // contract: remoteAbort must also unblock a blocked writer
                baseAbort.run();
            };
            ExecutorService pumpExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "relay-test-pump-caller-stall");
                thread.setDaemon(true);
                return thread;
            });
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, LIMITS,
                        abortUnblockingWriter, "relay-test-stall", Duration.ofMillis(250)));
                OutputStream localOut = fixture.localPeer.getOutputStream();
                Frame bulkFrame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK,
                        StreamType.BULK.defaultPriority(), 2L, 0L, 0, new byte[]{1, 2, 3});
                localOut.write(FrameCodec.encode(bulkFrame, LIMITS));
                localOut.flush();
                assertTrue(writeEntered.await(5, TimeUnit.SECONDS));
                assertTrue(result.get(5, TimeUnit.SECONDS),
                        "a writer stuck beyond the stall timeout must fail the session instead of hanging");
                assertTrue(fixture.remoteAborted.get(), "stall timeout must invoke remoteAbort");
            } finally {
                releaseWrite.countDown();
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(30)
    void manyInterleavedFramesKeepExactPerStreamOrderThroughQueuesSchedulerAndWriters() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ExecutorService pumpExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "relay-test-pump-caller-order");
                thread.setDaemon(true);
                return thread;
            });
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, LIMITS,
                        fixture.abortAction(), "relay-test-order"));
                int framesPerStream = 256; // 5 x 256 = 1280-frame synthetic loopback/Piped stress below the 64 KiB pipe buffer
                OutputStream localOut = fixture.localPeer.getOutputStream();
                for (int i = 0; i < framesPerStream; i++) {
                    for (StreamType type : StreamType.values()) {
                        byte[] payload = new byte[64];
                        payload[0] = (byte) type.ordinal();
                        payload[1] = (byte) i;
                        Frame frame = new Frame(FrameType.MINECRAFT_PACKET, 0, type, type.defaultPriority(),
                                2L + i, 0L, 0, payload);
                        localOut.write(FrameCodec.encode(frame, LIMITS));
                    }
                }
                localOut.flush();
                fixture.localPeer.shutdownOutput();
                for (PipedOutputStream remoteWriter : fixture.remoteWriters.values()) {
                    remoteWriter.close();
                }
                assertFalse(result.get(10, TimeUnit.SECONDS), "ordered multi-stream transfer should finish cleanly");
                for (StreamType type : StreamType.values()) {
                    FrameInputStream peerIn = new FrameInputStream(fixture.peerInputs.get(type), LIMITS);
                    for (int i = 0; i < framesPerStream; i++) {
                        Frame received = peerIn.readFrame();
                        assertNotNull(received, "missing frame " + i + " on " + type);
                        assertEquals(type, received.streamType());
                        assertEquals(2L + i, received.sequence(), "per-stream sequence order changed on " + type);
                        assertEquals((byte) type.ordinal(), received.payload()[0]);
                        assertEquals((byte) i, received.payload()[1]);
                    }
                    assertTrue(peerIn.readFrame() == null, "no extra frames expected on " + type);
                }
            } finally {
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void singleRemoteStreamEofBeforeLocalTeardownFailsAndAbortsWholeSession() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ExecutorService pumpExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "relay-test-pump-caller");
                thread.setDaemon(true);
                return thread;
            });
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, LIMITS,
                        fixture.abortAction(), "relay-test"));
                // Let the relay threads start, then close only the remote BULK stream's output.
                Thread.sleep(150);
                fixture.remoteWriters.get(StreamType.BULK).close();
                assertTrue(result.get(5, TimeUnit.SECONDS),
                        "a single premature remote stream EOF must make pump report failure");
                assertTrue(fixture.remoteAborted.get(), "the whole session/connection must be aborted");
                assertTrue(fixture.localRelay.isClosed(), "the loopback Minecraft socket must be closed");
            } finally {
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void remoteCoordinatedFiveStreamFinIsCleanAfterLocalPeerCloses() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ExecutorService pumpExecutor = Executors.newSingleThreadExecutor();
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, LIMITS,
                        fixture.abortAction(), "relay-test-peer-clean"));
                Thread.sleep(150);
                // Peer-initiated teardown: all five remote outputs FIN together. The relay must
                // treat this coordinated EOF as clean, propagate EOF to local output, and not
                // abort the connection. The local Minecraft peer then closes its input too.
                for (PipedOutputStream writer : fixture.remoteWriters.values()) {
                    writer.close();
                }
                Thread.sleep(200);
                fixture.localPeer.shutdownOutput();
                assertFalse(result.get(5, TimeUnit.SECONDS), "coordinated remote FIN is a clean peer-initiated teardown");
                assertFalse(fixture.remoteAborted.get(), "clean peer teardown must not call remoteAbort");
            } finally {
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void localHalfCloseThenRemoteFinishIsACleanShutdown() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ExecutorService pumpExecutor = Executors.newSingleThreadExecutor();
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, LIMITS,
                        fixture.abortAction(), "relay-test-clean"));
                Thread.sleep(150);
                // Local Minecraft side closes first. The upload thread observes EOF, sets
                // localEof and half-closes (FIN) all five QUIC outputs; then remote FINs are
                // expected teardown and pump must finish without failing.
                fixture.localPeer.shutdownOutput();
                Thread.sleep(250);
                for (PipedOutputStream writer : fixture.remoteWriters.values()) {
                    writer.close();
                }
                assertFalse(result.get(5, TimeUnit.SECONDS), "locally initiated teardown should be clean");
                assertFalse(fixture.remoteAborted.get(), "clean teardown must not call remoteAbort");
            } finally {
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void inboundDependencyWaitsForRealtimeThenWritesTargetBeforeDependent() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.localPeer.setSoTimeout(5000);
            ExecutorService pumpExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "relay-test-pump-caller-dependency");
                thread.setDaemon(true);
                return thread;
            });
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, LIMITS,
                        fixture.abortAction(), "relay-test-dependency"));
                long dependency = top.lsfstudio.quic.ordering.LsfFrameRef.encodeDependency(StreamType.REALTIME, 2L);
                Frame interaction = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.INTERACTION,
                        StreamType.INTERACTION.defaultPriority(), 2L, dependency, 0x36, new byte[]{0x36, 1});
                fixture.remoteWriters.get(StreamType.INTERACTION).write(FrameCodec.encode(interaction, LIMITS));
                fixture.remoteWriters.get(StreamType.INTERACTION).flush();
                Thread.sleep(200);
                assertEquals(0, fixture.localPeer.getInputStream().available(),
                        "dependent S2 must be held until its S1 dependency is delivered");

                Frame realtime = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.REALTIME,
                        StreamType.REALTIME.defaultPriority(), 2L, 0L, 0x1A, new byte[]{0x1A, 2});
                fixture.remoteWriters.get(StreamType.REALTIME).write(FrameCodec.encode(realtime, LIMITS));
                fixture.remoteWriters.get(StreamType.REALTIME).flush();
                FrameInputStream localIn = new FrameInputStream(fixture.localPeer.getInputStream(), LIMITS);
                Frame first = localIn.readFrame();
                Frame second = localIn.readFrame();
                assertNotNull(first);
                assertNotNull(second);
                assertEquals(StreamType.REALTIME, first.streamType(), "dependency target is delivered first");
                assertEquals(2L, first.sequence());
                assertEquals(StreamType.INTERACTION, second.streamType());
                assertEquals(2L, second.sequence());
                assertEquals(dependency, second.dependency(), "dependency rides the real Frame wire format");
                for (PipedOutputStream writer : fixture.remoteWriters.values()) {
                    writer.close();
                }
                fixture.localPeer.shutdownOutput();
                assertFalse(result.get(5, TimeUnit.SECONDS), "clean remote FINs still close cleanly");
            } finally {
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void unresolvedInboundDependencyTimesOutAndFailsClosed() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ExecutorService pumpExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "relay-test-pump-caller-dependency-timeout");
                thread.setDaemon(true);
                return thread;
            });
            try {
                // Use a short writer-stall budget so relayDependencyTimeoutNanos stays near the old
                // 5 s wall-clock wait: max(5 s floor, 100 ms + 5 s margin) = 5.1 s.
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, LIMITS,
                        fixture.abortAction(), "relay-test-dependency-timeout", java.time.Duration.ofMillis(100)));
                long dependency = top.lsfstudio.quic.ordering.LsfFrameRef.encodeDependency(StreamType.REALTIME, 2L);
                Frame interaction = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.INTERACTION,
                        StreamType.INTERACTION.defaultPriority(), 2L, dependency, 0x36, new byte[]{0x36, 1});
                fixture.remoteWriters.get(StreamType.INTERACTION).write(FrameCodec.encode(interaction, LIMITS));
                fixture.remoteWriters.get(StreamType.INTERACTION).flush();
                assertTrue(result.get(8, TimeUnit.SECONDS),
                        "an unresolved dependency must time out and fail the relay rather than hang/lose the frame");
                assertTrue(fixture.remoteAborted.get());
            } finally {
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(25)
    void validLargeFrameNearWatermarkWaitsForDrainInsteadOfRejectingSession() throws Exception {
        // Pre-admission fix (T4): the old post-offer watermark check could reject a valid large
        // frame when queued bytes were in [hardLimit - wire, highWatermark). It must now wait
        // for the blocked BULK writer to drain, then deliver every frame in order.
        ProtocolLimits small = new ProtocolLimits(4096, 4096, 4096, 1500L, 1500L, 250L);
        try (Fixture fixture = new Fixture(small)) {
            GateBulkOutput gate = new GateBulkOutput(fixture.relayOutputs.get(StreamType.BULK));
            fixture.relayOutputs.put(StreamType.BULK, gate);
            CountDownLatch writeEntered = gate.blockNextWrite();
            ExecutorService pumpExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "relay-test-pump-caller-largeframe");
                thread.setDaemon(true);
                return thread;
            });
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, small,
                        fixture.abortAction(), "relay-test-largeframe"));
                OutputStream localOut = fixture.localPeer.getOutputStream();
                Frame[] expected = new Frame[6];
                int expectedWireBytes = 0;
                for (int i = 0; i < 5; i++) {
                    expected[i] = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK,
                            StreamType.BULK.defaultPriority(), 2L + i, 0L, 0, new byte[500]);
                    expectedWireBytes += FrameCodec.encode(expected[i], small).length;
                }
                expected[5] = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK,
                        StreamType.BULK.defaultPriority(), 7L, 0L, 0, new byte[3600]);
                byte[] largeWire = FrameCodec.encode(expected[5], small);
                expectedWireBytes += largeWire.length;
                assertTrue(expectedWireBytes > 4096,
                        "five small frames plus the large frame exceed the 4096-byte hard limit");
                assertTrue(largeWire.length <= 4096, "large frame alone fits the effective limit");
                for (int i = 0; i < 5; i++) {
                    localOut.write(FrameCodec.encode(expected[i], small));
                }
                localOut.flush();
                assertTrue(writeEntered.await(5, TimeUnit.SECONDS), "writer must block on first frame");
                localOut.write(largeWire);
                localOut.flush();
                Thread.sleep(400);
                assertFalse(result.isDone(), "a valid large frame must wait for room, not fail the session");
                assertFalse(fixture.remoteAborted.get(), "pre-admission waiting must not abort the session");
                gate.release();
                fixture.localPeer.shutdownOutput();
                for (PipedOutputStream writer : fixture.remoteWriters.values()) {
                    writer.close();
                }
                assertFalse(result.get(10, TimeUnit.SECONDS), "all frames must drain cleanly after release");
                FrameInputStream bulkIn = new FrameInputStream(fixture.peerInputs.get(StreamType.BULK), small);
                for (int i = 0; i < expected.length; i++) {
                    Frame got = bulkIn.readFrame();
                    assertNotNull(got, "missing BULK frame " + i);
                    assertEquals(2L + i, got.sequence(), "per-stream sequence order must be preserved");
                    assertArrayEquals(expected[i].payload(), got.payload());
                }
                assertNull(bulkIn.readFrame(), "no extra BULK frame expected");
            } finally {
                gate.release();
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(25)
    void spillEnabledBulkBacklogDoesNotPauseUploadAndRealtimeArrivesBeforeRelease(@TempDir Path spillDir) throws Exception {
        ProtocolLimits small = smallSpillLimits();
        try (Fixture fixture = new Fixture(small)) {
            GateBulkOutput gate = new GateBulkOutput(fixture.relayOutputs.get(StreamType.BULK));
            fixture.relayOutputs.put(StreamType.BULK, gate);
            CountDownLatch bulkWriteEntered = gate.blockNextWrite();
            ExecutorService pumpExecutor = pumpExecutor("relay-test-pump-caller-spill");
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, small,
                        fixture.abortAction(), "relay-test-spill",
                        LsfSpillPolicy.enabled(spillDir, 64 * 1024, 128 * 1024)));
                OutputStream localOut = fixture.localPeer.getOutputStream();
                int bulkFrames = 40;
                for (int i = 0; i < bulkFrames; i++) {
                    localOut.write(FrameCodec.encode(bulkFrame(2L + i, i, 200), small));
                }
                localOut.flush();
                assertTrue(bulkWriteEntered.await(5, TimeUnit.SECONDS), "BULK writer must block on its first frame");
                Frame realtime = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.REALTIME,
                        StreamType.REALTIME.defaultPriority(), 2L, 0L, 0, new byte[]{7, 7, 7});
                localOut.write(FrameCodec.encode(realtime, small));
                localOut.flush();
                PipedInputStream realtimePeerIn = fixture.peerInputs.get(StreamType.REALTIME);
                waitAvailable(realtimePeerIn, 1, 5000);
                Frame gotRealtime = new FrameInputStream(realtimePeerIn, small).readFrame();
                assertNotNull(gotRealtime);
                assertEquals(StreamType.REALTIME, gotRealtime.streamType());
                assertArrayEquals(realtime.payload(), gotRealtime.payload(),
                        "REALTIME must arrive while BULK is blocked and its spill is pending");
                assertFalse(result.isDone(), "blocked BULK with bounded spill must not end the session");
                assertFalse(fixture.remoteAborted.get());
                gate.release();
                fixture.localPeer.shutdownOutput();
                for (PipedOutputStream writer : fixture.remoteWriters.values()) {
                    writer.close();
                }
                assertFalse(result.get(10, TimeUnit.SECONDS), "clean teardown after spill drain");
                FrameInputStream bulkIn = new FrameInputStream(fixture.peerInputs.get(StreamType.BULK), small);
                for (int i = 0; i < bulkFrames; i++) {
                    Frame got = bulkIn.readFrame();
                    assertNotNull(got, "missing spilled BULK frame " + i);
                    assertEquals(2L + i, got.sequence(), "spill/refill must preserve per-stream FIFO");
                    assertEquals(200, got.payload().length);
                    assertEquals((byte) i, got.payload()[0]);
                    assertEquals((byte) (i >>> 8), got.payload()[1]);
                }
                assertNull(bulkIn.readFrame(), "no duplicate or extra BULK frame");
                try (var entries = Files.list(spillDir)) {
                    assertEquals(0L, entries.count(), "spill directory/files must be removed after pump");
                }
            } finally {
                gate.release();
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(35)
    void spillRefillPreservesPerStreamFifoAcrossRepeatedSpillBoundaries(@TempDir Path spillDir) throws Exception {
        ProtocolLimits small = smallSpillLimits();
        try (Fixture fixture = new Fixture(small)) {
            GateBulkOutput gate = new GateBulkOutput(fixture.relayOutputs.get(StreamType.BULK));
            fixture.relayOutputs.put(StreamType.BULK, gate);
            CountDownLatch firstEntered = gate.blockNextWrite();
            ExecutorService pumpExecutor = pumpExecutor("relay-test-pump-caller-spill-sticky");
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, small,
                        fixture.abortAction(), "relay-test-spill-sticky",
                        LsfSpillPolicy.enabled(spillDir, 64 * 1024, 128 * 1024)));
                OutputStream localOut = fixture.localPeer.getOutputStream();
                PipedInputStream bulkPeerIn = fixture.peerInputs.get(StreamType.BULK);
                PipedInputStream realtimePeerIn = fixture.peerInputs.get(StreamType.REALTIME);
                FrameInputStream realtimeIn = new FrameInputStream(realtimePeerIn, small);
                int firstBytes = writeBulkBatch(localOut, small, 2, 30, 0, 200);
                assertTrue(firstEntered.await(5, TimeUnit.SECONDS), "first BULK block must engage");
                localOut.write(FrameCodec.encode(realtimeFrame(2L), small));
                localOut.flush();
                waitAvailable(realtimePeerIn, 1, 5000);
                assertNotNull(realtimeIn.readFrame(), "REALTIME #1 must pass a spilled BULK backlog");
                gate.release();
                waitAvailable(bulkPeerIn, firstBytes, 8000);

                CountDownLatch secondEntered = gate.blockNextWrite();
                int secondBytes = writeBulkBatch(localOut, small, 32, 25, 30, 200);
                assertTrue(secondEntered.await(5, TimeUnit.SECONDS), "second BULK block must engage");
                localOut.write(FrameCodec.encode(realtimeFrame(3L), small));
                localOut.flush();
                waitAvailable(realtimePeerIn, 1, 5000);
                Frame secondRealtime = realtimeIn.readFrame();
                assertNotNull(secondRealtime);
                assertEquals(3L, secondRealtime.sequence());
                assertFalse(result.isDone(), "re-entering spill must not fail the session");
                assertFalse(fixture.remoteAborted.get());
                gate.release();
                waitAvailable(bulkPeerIn, firstBytes + secondBytes, 8000);

                CountDownLatch thirdEntered = gate.blockNextWrite();
                writeBulkBatch(localOut, small, 57, 20, 55, 200);
                assertTrue(thirdEntered.await(5, TimeUnit.SECONDS), "third BULK block must engage");
                localOut.write(FrameCodec.encode(realtimeFrame(4L), small));
                localOut.flush();
                waitAvailable(realtimePeerIn, 1, 5000);
                Frame thirdRealtime = realtimeIn.readFrame();
                assertNotNull(thirdRealtime);
                assertEquals(4L, thirdRealtime.sequence());
                gate.release();

                fixture.localPeer.shutdownOutput();
                for (PipedOutputStream writer : fixture.remoteWriters.values()) {
                    writer.close();
                }
                assertFalse(result.get(10, TimeUnit.SECONDS), "clean teardown after repeated spill boundaries");
                FrameInputStream bulkIn = new FrameInputStream(bulkPeerIn, small);
                int totalBulk = 30 + 25 + 20;
                for (int i = 0; i < totalBulk; i++) {
                    Frame got = bulkIn.readFrame();
                    assertNotNull(got, "missing BULK frame " + i + " after repeated spill");
                    assertEquals(2L + i, got.sequence(), "exactly-once per-stream order expected");
                    assertEquals(200, got.payload().length);
                    assertEquals((byte) i, got.payload()[0]);
                    assertEquals((byte) (i >>> 8), got.payload()[1]);
                }
                assertNull(bulkIn.readFrame(), "no duplicate BULK frame after refill");
                try (var entries = Files.list(spillDir)) {
                    assertEquals(0L, entries.count(), "spill files must be deleted after clean exit");
                }
            } finally {
                gate.release();
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(25)
    void spillQuotaExhaustionFallsBackToUploadPauseWithoutLosingFrames(@TempDir Path spillDir) throws Exception {
        ProtocolLimits small = smallSpillLimits();
        try (Fixture fixture = new Fixture(small)) {
            GateBulkOutput gate = new GateBulkOutput(fixture.relayOutputs.get(StreamType.BULK));
            fixture.relayOutputs.put(StreamType.BULK, gate);
            CountDownLatch bulkWriteEntered = gate.blockNextWrite();
            ExecutorService pumpExecutor = pumpExecutor("relay-test-pump-caller-spill-quota");
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, small,
                        fixture.abortAction(), "relay-test-spill-quota",
                        LsfSpillPolicy.enabled(spillDir, 1024, 4096)));
                OutputStream localOut = fixture.localPeer.getOutputStream();
                int bulkFrames = 40;
                for (int i = 0; i < bulkFrames; i++) {
                    localOut.write(FrameCodec.encode(bulkFrame(2L + i, i, 200), small));
                }
                localOut.flush();
                assertTrue(bulkWriteEntered.await(5, TimeUnit.SECONDS));
                Frame realtime = realtimeFrame(2L);
                localOut.write(FrameCodec.encode(realtime, small));
                localOut.flush();
                Thread.sleep(700);
                PipedInputStream realtimePeerIn = fixture.peerInputs.get(StreamType.REALTIME);
                assertEquals(0, realtimePeerIn.available(),
                        "with spill quota exhausted, upload must pause before the queued REALTIME frame");
                assertFalse(result.isDone(), "quota-exhausted fallback is a pause, not a failure");
                assertFalse(fixture.remoteAborted.get());
                gate.release();
                waitAvailable(realtimePeerIn, 1, 8000);
                Frame gotRealtime = new FrameInputStream(realtimePeerIn, small).readFrame();
                assertNotNull(gotRealtime);
                assertEquals(StreamType.REALTIME, gotRealtime.streamType());
                fixture.localPeer.shutdownOutput();
                for (PipedOutputStream writer : fixture.remoteWriters.values()) {
                    writer.close();
                }
                assertFalse(result.get(10, TimeUnit.SECONDS), "all frames must drain after quota pause resumes");
                FrameInputStream bulkIn = new FrameInputStream(fixture.peerInputs.get(StreamType.BULK), small);
                for (int i = 0; i < bulkFrames; i++) {
                    Frame got = bulkIn.readFrame();
                    assertNotNull(got, "lost BULK frame " + i + " after quota-full pause");
                    assertEquals(2L + i, got.sequence());
                    assertEquals(200, got.payload().length);
                    assertEquals((byte) i, got.payload()[0]);
                }
                assertNull(bulkIn.readFrame());
                try (var entries = Files.list(spillDir)) {
                    assertEquals(0L, entries.count(), "spill files must be deleted after quota fallback");
                }
            } finally {
                gate.release();
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(25)
    void spillDrainsBeforeFinWhenLocalInputEndsWhileBulkWriterIsBlocked(@TempDir Path spillDir) throws Exception {
        ProtocolLimits small = smallSpillLimits();
        try (Fixture fixture = new Fixture(small)) {
            GateBulkOutput gate = new GateBulkOutput(fixture.relayOutputs.get(StreamType.BULK));
            fixture.relayOutputs.put(StreamType.BULK, gate);
            CountDownLatch bulkWriteEntered = gate.blockNextWrite();
            ExecutorService pumpExecutor = pumpExecutor("relay-test-pump-caller-spill-eof");
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, small,
                        fixture.abortAction(), "relay-test-spill-eof",
                        LsfSpillPolicy.enabled(spillDir, 64 * 1024, 128 * 1024)));
                OutputStream localOut = fixture.localPeer.getOutputStream();
                int bulkFrames = 30;
                for (int i = 0; i < bulkFrames; i++) {
                    localOut.write(FrameCodec.encode(bulkFrame(2L + i, i, 200), small));
                }
                localOut.flush();
                assertTrue(bulkWriteEntered.await(5, TimeUnit.SECONDS));
                localOut.write(FrameCodec.encode(realtimeFrame(2L), small));
                localOut.flush();
                PipedInputStream realtimePeerIn = fixture.peerInputs.get(StreamType.REALTIME);
                waitAvailable(realtimePeerIn, 1, 5000);
                FrameInputStream realtimeIn = new FrameInputStream(realtimePeerIn, small);
                assertNotNull(realtimeIn.readFrame());
                // Local EOF arrives while BULK still has spilled frames and its writer is blocked.
                fixture.localPeer.shutdownOutput();
                Thread.sleep(400);
                assertFalse(result.isDone(), "relay must wait for spilled frames before FIN/exit");
                assertFalse(fixture.remoteAborted.get());
                assertEquals(0, fixture.peerInputs.get(StreamType.BULK).available(),
                        "BULK data remains blocked before the writer is released");
                gate.release();
                FrameInputStream bulkIn = new FrameInputStream(fixture.peerInputs.get(StreamType.BULK), small);
                for (int i = 0; i < bulkFrames; i++) {
                    Frame got = bulkIn.readFrame();
                    assertNotNull(got, "missing BULK frame " + i + " during EOF spill drain");
                    assertEquals(2L + i, got.sequence());
                    assertEquals((byte) i, got.payload()[0]);
                }
                for (PipedOutputStream writer : fixture.remoteWriters.values()) {
                    writer.close();
                }
                assertFalse(result.get(10, TimeUnit.SECONDS), "local EOF with spill drain must stay clean");
                // PipedInputStream can throw "Write end dead" between the writer thread exiting
                // and upload.close() closing the pipe, so assert FIN only after pump completion.
                assertNull(bulkIn.readFrame(), "BULK FIN must follow every spilled frame");
                assertNull(realtimeIn.readFrame(), "REALTIME FIN follows the drained local EOF");
                try (var entries = Files.list(spillDir)) {
                    assertEquals(0L, entries.count(), "spill files must be deleted after EOF drain");
                }
            } finally {
                gate.release();
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void spillAppendIoFailureFailsSessionClosedAndCleansUp(@TempDir Path spillBase) throws Exception {
        ProtocolLimits small = smallSpillLimits();
        try (Fixture fixture = new Fixture(small)) {
            GateBulkOutput gate = new GateBulkOutput(fixture.relayOutputs.get(StreamType.BULK));
            fixture.relayOutputs.put(StreamType.BULK, gate);
            gate.blockNextWrite();
            ExecutorService pumpExecutor = pumpExecutor("relay-test-pump-caller-spill-iofail");
            try {
                Runnable abort = () -> {
                    gate.release(); // contract: abort must unblock the writer / this gate
                    fixture.abortAction().run();
                };
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, small,
                        abort, "relay-test-spill-iofail",
                        LsfSpillPolicy.enabled(spillBase, 64 * 1024, 128 * 1024)));
                Path sessionDir = awaitSpillSessionDirectory(spillBase, 5000);
                // Remove the empty session directory before the first spill append. No lane file
                // exists yet, so a later spill append hits a deterministic filesystem failure.
                Files.delete(sessionDir);
                OutputStream localOut = fixture.localPeer.getOutputStream();
                try {
                    for (int i = 0; i < 40; i++) {
                        localOut.write(FrameCodec.encode(bulkFrame(2L + i, i, 200), small));
                    }
                    localOut.flush();
                } catch (IOException expectedClosedByFail) {
                    // fail() closes the loopback socket while the test is still producing frames;
                    // the fail-closed outcome is asserted below.
                }
                assertTrue(result.get(10, TimeUnit.SECONDS),
                        "a spill append IO failure must fail the session closed");
                assertTrue(fixture.remoteAborted.get(), "spill IO failure must invoke remoteAbort");
                assertTrue(fixture.localRelay.isClosed(), "spill IO failure fail() must close the local socket");
                try (var entries = Files.list(spillBase)) {
                    assertEquals(0L, entries.count(), "no spill files may be left after fail-closed cleanup");
                }
            } finally {
                gate.release();
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(35)
    void spillModeWatchdogToleratesBlockedStreamWhileRealtimeKeepsProgressing(@TempDir Path spillDir) throws Exception {
        ProtocolLimits small = smallSpillLimits();
        try (Fixture fixture = new Fixture(small)) {
            GateBulkOutput gate = new GateBulkOutput(fixture.relayOutputs.get(StreamType.BULK));
            fixture.relayOutputs.put(StreamType.BULK, gate);
            CountDownLatch bulkWriteEntered = gate.blockNextWrite();
            ExecutorService pumpExecutor = pumpExecutor("relay-test-pump-caller-spill-watchdog");
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, small,
                        fixture.abortAction(), "relay-test-spill-watchdog", Duration.ofMillis(2000),
                        LsfSpillPolicy.enabled(spillDir, 64 * 1024, 128 * 1024)));
                OutputStream localOut = fixture.localPeer.getOutputStream();
                for (int i = 0; i < 40; i++) {
                    localOut.write(FrameCodec.encode(bulkFrame(2L + i, i, 200), small));
                }
                localOut.flush();
                assertTrue(bulkWriteEntered.await(5, TimeUnit.SECONDS));
                PipedInputStream realtimePeerIn = fixture.peerInputs.get(StreamType.REALTIME);
                FrameInputStream realtimeIn = new FrameInputStream(realtimePeerIn, small);
                long realtimeSequence = 2L;
                for (int round = 0; round < 7; round++) {
                    localOut.write(FrameCodec.encode(realtimeFrame(realtimeSequence++), small));
                    localOut.flush();
                    waitAvailable(realtimePeerIn, 1, 5000);
                    assertNotNull(realtimeIn.readFrame(), "REALTIME progress frame " + round);
                    Thread.sleep(350);
                    assertFalse(result.isDone(),
                            "no-progress watchdog must not fail while another stream keeps progressing (round " + round + ")");
                    assertFalse(fixture.remoteAborted.get());
                }
                // More than the 2000 ms timeout elapsed with the BULK writer blocked the whole time.
                gate.release();
                fixture.localPeer.shutdownOutput();
                for (PipedOutputStream writer : fixture.remoteWriters.values()) {
                    writer.close();
                }
                assertFalse(result.get(10, TimeUnit.SECONDS), "clean teardown after watchdog tolerance phase");
            } finally {
                gate.release();
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void spillModeWatchdogStillFailsWhenNoWriterMakesProgress(@TempDir Path spillDir) throws Exception {
        ProtocolLimits small = smallSpillLimits();
        try (Fixture fixture = new Fixture(small)) {
            GateBulkOutput gate = new GateBulkOutput(fixture.relayOutputs.get(StreamType.BULK));
            fixture.relayOutputs.put(StreamType.BULK, gate);
            gate.blockNextWrite();
            ExecutorService pumpExecutor = pumpExecutor("relay-test-pump-caller-spill-watchdog-fail");
            try {
                Runnable abort = () -> {
                    gate.release();
                    fixture.abortAction().run();
                };
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, small,
                        abort, "relay-test-spill-watchdog-fail", Duration.ofMillis(250),
                        LsfSpillPolicy.enabled(spillDir, 64 * 1024, 128 * 1024)));
                OutputStream localOut = fixture.localPeer.getOutputStream();
                try {
                    for (int i = 0; i < 40; i++) {
                        localOut.write(FrameCodec.encode(bulkFrame(2L + i, i, 200), small));
                    }
                    localOut.flush();
                } catch (IOException expectedClosedByFail) {
                    // The watchdog may fail the session while the test is still producing frames.
                }
                assertTrue(result.get(10, TimeUnit.SECONDS),
                        "spill mode must still fail closed when no outbound writer makes progress");
                assertTrue(fixture.remoteAborted.get());
                assertTrue(fixture.localRelay.isClosed());
            } finally {
                gate.release();
                pumpExecutor.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void spillModeWatchdogResetsBaselineForFirstFrameAfterIdle(@TempDir Path spillDir) throws Exception {
        ProtocolLimits small = smallSpillLimits();
        try (Fixture fixture = new Fixture(small)) {
            ExecutorService pumpExecutor = pumpExecutor("relay-test-spill-watchdog-idle");
            try {
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, small,
                        fixture.abortAction(), "relay-test-spill-watchdog-idle", Duration.ofMillis(300),
                        LsfSpillPolicy.enabled(spillDir, 64 * 1024, 128 * 1024)));
                Thread.sleep(700); // connection is idle for longer than the no-progress timeout
                OutputStream localOut = fixture.localPeer.getOutputStream();
                localOut.write(FrameCodec.encode(bulkFrame(2L, 1, 200), small));
                localOut.flush();
                PipedInputStream peerIn = fixture.peerInputs.get(StreamType.BULK);
                waitAvailable(peerIn, 1, 5000);
                FrameInputStream in = new FrameInputStream(peerIn, small);
                assertNotNull(in.readFrame());
                assertFalse(result.isDone(),
                        "the first outbound frame after an idle period must not be killed by a stale watchdog baseline");
                assertFalse(fixture.remoteAborted.get());
                fixture.localPeer.shutdownOutput();
                for (PipedOutputStream writer : fixture.remoteWriters.values()) {
                    writer.close();
                }
                assertFalse(result.get(5, TimeUnit.SECONDS));
            } finally {
                pumpExecutor.shutdownNow();
            }
        }
    }

    private static ProtocolLimits smallSpillLimits() {
        return new ProtocolLimits(1024, 1000, 4096, 2400L, 1200L, 250L);
    }

    private static ExecutorService pumpExecutor(String name) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    private static Frame bulkFrame(long sequence, int marker, int payloadLength) {
        byte[] payload = new byte[payloadLength];
        payload[0] = (byte) marker;
        payload[1] = (byte) (marker >>> 8);
        return new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK,
                StreamType.BULK.defaultPriority(), sequence, 0L, 0, payload);
    }

    private static Frame realtimeFrame(long sequence) {
        return new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.REALTIME,
                StreamType.REALTIME.defaultPriority(), sequence, 0L, 0, new byte[]{7, 7, 7});
    }

    private static int writeBulkBatch(OutputStream localOut, ProtocolLimits limits, int firstSequence,
                                      int count, int firstMarker, int payloadLength) throws IOException {
        int wireBytes = 0;
        for (int i = 0; i < count; i++) {
            byte[] wire = FrameCodec.encode(bulkFrame(firstSequence + i, firstMarker + i, payloadLength), limits);
            localOut.write(wire);
            wireBytes += wire.length;
        }
        localOut.flush();
        return wireBytes;
    }

    private static void waitAvailable(InputStream input, int atLeastBytes, long timeoutMillis) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (input.available() < atLeastBytes && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(input.available() >= atLeastBytes,
                "expected at least " + atLeastBytes + " readable bytes, got " + input.available());
    }

    private static Path awaitSpillSessionDirectory(Path baseDir, long timeoutMillis) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (Files.isDirectory(baseDir)) {
                try (var entries = Files.list(baseDir)) {
                    Path found = entries.filter(Files::isDirectory).findFirst().orElse(null);
                    if (found != null) {
                        return found;
                    }
                }
            }
            Thread.sleep(10);
        }
        throw new AssertionError("spill session directory did not appear below " + baseDir);
    }

    /** Test OutputStream whose writes can be blocked/released and re-blocked per phase. */
    private static final class GateBulkOutput extends OutputStream {
        private final OutputStream delegate;
        private final Object gate = new Object();
        private boolean blocked;
        private CountDownLatch blockEntered = new CountDownLatch(0);

        GateBulkOutput(OutputStream delegate) {
            this.delegate = delegate;
        }

        CountDownLatch blockNextWrite() {
            synchronized (gate) {
                blocked = true;
                blockEntered = new CountDownLatch(1);
                return blockEntered;
            }
        }

        void release() {
            synchronized (gate) {
                blocked = false;
                gate.notifyAll();
            }
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            synchronized (gate) {
                if (blocked) {
                    blockEntered.countDown();
                    while (blocked) {
                        try {
                            gate.wait();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("interrupted while gate-blocked", e);
                        }
                    }
                }
            }
            delegate.write(bytes, offset, length);
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }
}
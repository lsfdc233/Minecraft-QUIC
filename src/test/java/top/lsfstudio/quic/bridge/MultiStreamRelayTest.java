package top.lsfstudio.quic.bridge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, LIMITS,
                        fixture.abortAction(), "relay-test-dependency-timeout"));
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
    @Timeout(20)
    void queueHardLimitRejectionFailsSessionAndInvokesRemoteAbort() throws Exception {
        ProtocolLimits small = new ProtocolLimits(4096, 4096, 4096, 1500L, 1500L, 250L);
        // Relay raises the effective stream/total queue budget to max(maxStreamQueuedBytes, maxFrameSize)
        // = 4096 and uses the 75% high watermark (3072). A 1900-byte payload (~1918 wire) is below
        // the watermark so upload proceeds; a following 2400-byte payload pushes over the 4096 hard
        // limit and must be rejected -> fail(). The BULK writer is blocked so nothing drains meanwhile.
        try (Fixture fixture = new Fixture(small)) {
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
                            throw new IOException("interrupted blocked writer", e);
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
                Thread thread = new Thread(r, "relay-test-pump-caller-hardlimit");
                thread.setDaemon(true);
                return thread;
            });
            try {
                Runnable abort = () -> {
                    releaseWrite.countDown();
                    fixture.abortAction().run();
                };
                Future<Boolean> result = pumpExecutor.submit(() -> MultiStreamRelay.pump(
                        fixture.localRelay, fixture.readers, fixture.relayOutputs, small,
                        abort, "relay-test-hardlimit"));
                OutputStream localOut = fixture.localPeer.getOutputStream();
                Frame first = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK,
                        StreamType.BULK.defaultPriority(), 2L, 0L, 0, new byte[500]);
                byte[] secondBytes = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK,
                        StreamType.BULK.defaultPriority(), 7L, 0L, 0, new byte[3600]).payload();
                Frame second = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK,
                        StreamType.BULK.defaultPriority(), 7L, 0L, 0, secondBytes);
                byte[] firstWireBytes = FrameCodec.encode(first, small);
                byte[] secondWireBytes = FrameCodec.encode(second, small);
                int firstWire = firstWireBytes.length;
                int secondWire = secondWireBytes.length;
                assertTrue(firstWire < 3072, "first frame below high watermark: " + firstWire);
                assertTrue(firstWire * 5 + secondWire > 4096,
                        "five small frames plus large frame must exceed hard limit: " + (firstWire * 5 + secondWire));
                assertTrue(secondWire <= 4096);
                localOut.write(firstWireBytes);
                localOut.flush();
                assertTrue(writeEntered.await(5, TimeUnit.SECONDS), "writer must block on first frame");
                // Five small frames total: at most four can move into the writer mailbox. At least
                // one (~518 B) remains queued, then a ~3618 B frame would push the queue past 4096.
                for (int i = 0; i < 4; i++) {
                    localOut.write(firstWireBytes);
                }
                localOut.write(secondWireBytes);
                localOut.flush();
                assertTrue(result.get(5, TimeUnit.SECONDS),
                        "hard byte-limit rejection must fail the relay session instead of losing the frame");
                assertTrue(fixture.remoteAborted.get(), "queue rejection must invoke remoteAbort");
                assertTrue(fixture.localRelay.isClosed(), "queue rejection fail() must close the loopback socket");
            } finally {
                releaseWrite.countDown();
                pumpExecutor.shutdownNow();
            }
        }
    }
}
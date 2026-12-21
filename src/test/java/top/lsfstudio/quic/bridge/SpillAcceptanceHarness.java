package top.lsfstudio.quic.bridge;

import top.lsfstudio.quic.backpressure.LsfSpillPolicy;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Phase 4A automated spill-acceptance harness. It drives a real MultiStreamRelay over real
 * loopback TCP sockets for the local Minecraft side and the five remote stream outputs, with a
 * permit-controlled BULK consumer, real Frame v2 wire bytes and concurrent FIFO consumers/checks.
 * The package-private relay observer supplies mid-run spill metrics (appended/delivered/pending).
 */
final class SpillAcceptanceHarness {
    private SpillAcceptanceHarness() {
    }

    static byte[] payloadFor(int marker, int length) {
        byte[] payload = new byte[length];
        payload[0] = (byte) marker;
        payload[1] = (byte) (marker >>> 8);
        payload[2] = (byte) (marker >>> 16);
        payload[3] = (byte) (marker >>> 24);
        for (int i = 4; i < length; i++) {
            payload[i] = (byte) (marker * 31 + i * 7);
        }
        return payload;
    }

    static Frame bulkFrame(int sequence, int payloadLength) {
        return new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.BULK,
                StreamType.BULK.defaultPriority(), sequence, 0L, 0,
                payloadFor(sequence - 2, payloadLength));
    }

    static Frame realtimeFrame(int sequence, int payloadLength) {
        return new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.REALTIME,
                StreamType.REALTIME.defaultPriority(), sequence, 0L, 0,
                payloadFor(sequence, payloadLength));
    }

    static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }

    static FileScan scanSpillFiles(Path baseDir) throws IOException {
        if (!Files.isDirectory(baseDir)) {
            return new FileScan(0, 0, 0L, 0L, Map.of());
        }
        int sessionDirs = 0;
        int files = 0;
        long totalBytes = 0L;
        long maxFileBytes = 0L;
        Map<String, Long> perDir = new LinkedHashMap<>();
        List<Path> dirs;
        try (var stream = Files.list(baseDir)) {
            dirs = stream.filter(Files::isDirectory).sorted().toList();
        }
        for (Path dir : dirs) {
            sessionDirs++;
            long dirTotal = 0L;
            List<Path> paths;
            try (var stream = Files.list(dir)) {
                paths = stream.filter(Files::isRegularFile).toList();
            }
            for (Path path : paths) {
                long size = Files.size(path);
                files++;
                dirTotal += size;
                totalBytes += size;
                maxFileBytes = Math.max(maxFileBytes, size);
            }
            perDir.put(dir.getFileName().toString(), dirTotal);
        }
        return new FileScan(sessionDirs, files, totalBytes, maxFileBytes, perDir);
    }

    record FileScan(int sessionDirs, int files, long totalBytes, long maxFileBytes, Map<String, Long> perDirBytes) {
    }

    record ReceivedFrame(long sequence, byte[] payload, long receivedNanos) {
    }

    /** OutputStream gate: each write consumes one permit; with zero permits the writer blocks. */
    static final class PermitBulkOutput extends OutputStream {
        private static final long UNLIMITED = Long.MAX_VALUE / 4;
        private final OutputStream delegate;
        private final Object gate = new Object();
        private long permits;
        private boolean closed;

        PermitBulkOutput(OutputStream delegate) {
            this.delegate = delegate;
        }

        void allowWrites(int count) {
            if (count <= 0) {
                return;
            }
            synchronized (gate) {
                permits = Math.min(UNLIMITED, permits + count);
                gate.notifyAll();
            }
        }

        void releaseAll() {
            synchronized (gate) {
                permits = UNLIMITED;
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
                while (permits == 0L && !closed) {
                    try {
                        gate.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted while waiting for BULK permit", e);
                    }
                }
                if (closed) {
                    throw new IOException("BULK harness output is closed");
                }
                if (permits != UNLIMITED) {
                    permits--;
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
            synchronized (gate) {
                if (closed) {
                    return;
                }
                closed = true;
                gate.notifyAll();
            }
            delegate.close();
        }
    }

    /** One isolated relay session with a real local loopback socket and per-stream remote sockets. */
    static final class Session implements AutoCloseable {
        final String name;
        final ProtocolLimits limits;
        final LsfSpillPolicy policy;
        final int bulkPayloadLength;
        final int realtimePayloadLength;

        private final Socket localPeer;
        private final Socket localRelay;
        private final ServerSocket localServer;
        private final EnumMap<StreamType, FrameInputStream> relayReaders = new EnumMap<>(StreamType.class);
        private final EnumMap<StreamType, PipedOutputStream> remoteWriters = new EnumMap<>(StreamType.class);
        private final EnumMap<StreamType, Socket> peerSockets = new EnumMap<>(StreamType.class);
        private final EnumMap<StreamType, OutputStream> relayOutputs = new EnumMap<>(StreamType.class);
        private final PermitBulkOutput bulkOutput;
        private final OutputStream localOut;
        private final Object localWriteLock = new Object();
        private final ExecutorService pumpExecutor;
        private final AtomicReference<MultiStreamRelay.SpillMetrics> latest =
                new AtomicReference<>(MultiStreamRelay.SpillMetrics.disabled());
        private final AtomicLong peakPendingBytes = new AtomicLong();
        private final AtomicLong peakPendingFrames = new AtomicLong();
        private final AtomicLong peakTotalFileBytes = new AtomicLong();
        private final AtomicLong peakMaxFileBytes = new AtomicLong();
        private final AtomicBoolean remoteAborted = new AtomicBoolean();
        private final List<ReceivedFrame> bulkReceived = Collections.synchronizedList(new ArrayList<>());
        private final List<ReceivedFrame> realtimeReceived = Collections.synchronizedList(new ArrayList<>());
        private final ConcurrentHashMap<Long, Long> realtimeSentNanos = new ConcurrentHashMap<>();
        private final AtomicReference<Throwable> bulkConsumerFailure = new AtomicReference<>();
        private final AtomicReference<Throwable> realtimeConsumerFailure = new AtomicReference<>();
        private final AtomicBoolean bulkEof = new AtomicBoolean();
        private final AtomicBoolean realtimeEof = new AtomicBoolean();
        private final Thread bulkConsumer;
        private final Thread realtimeConsumer;
        private Future<Boolean> pumpFuture;
        private boolean closed;

        Session(String name, ProtocolLimits limits, LsfSpillPolicy policy,
                int bulkPayloadLength, int realtimePayloadLength) throws IOException {
            this.name = name;
            this.limits = limits;
            this.policy = policy;
            this.bulkPayloadLength = bulkPayloadLength;
            this.realtimePayloadLength = realtimePayloadLength;
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            localServer = new ServerSocket(0, 1, loopback);
            localPeer = new Socket(loopback, localServer.getLocalPort());
            localRelay = localServer.accept();
            localPeer.setTcpNoDelay(true);
            localRelay.setTcpNoDelay(true);
            PermitBulkOutput bulkTemp = null;
            try {
                for (StreamType type : StreamType.values()) {
                    PipedInputStream readerIn = new PipedInputStream(64 * 1024);
                    PipedOutputStream remoteWriter = new PipedOutputStream(readerIn);
                    remoteWriters.put(type, remoteWriter);
                    relayReaders.put(type, new FrameInputStream(readerIn, limits));
                    ServerSocket pairServer = new ServerSocket(0, 1, loopback);
                    Socket consumer = new Socket(loopback, pairServer.getLocalPort());
                    Socket relaySide = pairServer.accept();
                    pairServer.close();
                    consumer.setTcpNoDelay(true);
                    relaySide.setTcpNoDelay(true);
                    peerSockets.put(type, consumer);
                    OutputStream out = relaySide.getOutputStream();
                    if (type == StreamType.BULK) {
                        bulkTemp = new PermitBulkOutput(out);
                        relayOutputs.put(type, bulkTemp);
                    } else {
                        relayOutputs.put(type, out);
                    }
                }
            } catch (IOException setupFailure) {
                closeQuietly(localPeer);
                closeQuietly(localRelay);
                closeQuietly(localServer);
                throw setupFailure;
            }
            this.bulkOutput = Objects.requireNonNull(bulkTemp, "BULK output was not created");
            this.localOut = localPeer.getOutputStream();
            this.pumpExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "phase4a-" + name + "-pump-caller");
                thread.setDaemon(true);
                return thread;
            });
            this.bulkConsumer = newConsumer(StreamType.BULK, bulkReceived, bulkConsumerFailure, bulkEof);
            this.realtimeConsumer = newConsumer(StreamType.REALTIME, realtimeReceived, realtimeConsumerFailure, realtimeEof);
        }

        private Thread newConsumer(StreamType type, List<ReceivedFrame> sink,
                                   AtomicReference<Throwable> failure, AtomicBoolean eof) {
            Thread thread = new Thread(() -> {
                try (InputStream in = peerSockets.get(type).getInputStream()) {
                    FrameInputStream frames = new FrameInputStream(in, limits);
                    Frame frame;
                    while ((frame = frames.readFrame()) != null) {
                        if (frame.frameType() != FrameType.MINECRAFT_PACKET || frame.streamType() != type) {
                            throw new IOException("unexpected frame on " + type + ": " + frame);
                        }
                        sink.add(new ReceivedFrame(frame.sequence(), frame.payload(), System.nanoTime()));
                    }
                    eof.set(true);
                } catch (Throwable consumerFailure) {
                    failure.set(consumerFailure);
                }
            }, "phase4a-" + name + "-" + type.name().toLowerCase() + "-consumer");
            thread.setDaemon(true);
            return thread;
        }

        void start() {
            if (pumpFuture != null) {
                throw new IllegalStateException("session already started");
            }
            pumpFuture = pumpExecutor.submit(() -> MultiStreamRelay.pump(localRelay, relayReaders, relayOutputs,
                    limits, this::onAbort, "phase4a-" + name, Duration.ofSeconds(30), policy, this::onMetrics));
            bulkConsumer.start();
            realtimeConsumer.start();
            try {
                awaitCondition(() -> latest.get().enabled(), 5000, "spill observer initial snapshot");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted waiting for spill observer", e);
            }
        }

        private void onMetrics(MultiStreamRelay.SpillMetrics metrics) {
            latest.set(metrics);
            peakPendingBytes.accumulateAndGet(metrics.pendingBytes(), Math::max);
            peakPendingFrames.accumulateAndGet(metrics.pendingFrames(), Math::max);
            peakTotalFileBytes.accumulateAndGet(metrics.totalFileBytes(), Math::max);
            peakMaxFileBytes.accumulateAndGet(metrics.maxFileBytes(), Math::max);
        }

        private void onAbort() {
            remoteAborted.set(true);
            bulkOutput.releaseAll();
            for (PipedOutputStream writer : remoteWriters.values()) {
                closeQuietly(writer);
            }
        }

        void writeFrame(Frame frame) throws IOException {
            synchronized (localWriteLock) {
                localOut.write(FrameCodec.encode(frame, limits));
                localOut.flush();
            }
        }

        /** Sends count consecutive BULK frames starting at firstSequence; payload marker = seq-2. */
        void sendBulkBatch(int firstSequence, int count) throws IOException {
            synchronized (localWriteLock) {
                for (int i = 0; i < count; i++) {
                    int sequence = firstSequence + i;
                    localOut.write(FrameCodec.encode(bulkFrame(sequence, bulkPayloadLength), limits));
                }
                localOut.flush();
            }
        }

        void sendRealtimeFrame(int sequence) throws IOException {
            realtimeSentNanos.put((long) sequence, System.nanoTime());
            writeFrame(realtimeFrame(sequence, realtimePayloadLength));
        }

        Long realtimeSentNanos(long sequence) {
            return realtimeSentNanos.get(sequence);
        }

        void finishLocalInput() {
            try {
                localPeer.shutdownOutput();
            } catch (IOException e) {
                throw new AssertionError("could not half-close local peer output", e);
            }
        }

        void allowBulkWrites(int count) {
            bulkOutput.allowWrites(count);
        }

        void releaseAllBulkWrites() {
            bulkOutput.releaseAll();
        }

        void closeRemoteWriters() {
            for (PipedOutputStream writer : remoteWriters.values()) {
                closeQuietly(writer);
            }
        }

        int bulkReceivedCount() {
            return bulkReceived.size();
        }

        int realtimeReceivedCount() {
            return realtimeReceived.size();
        }

        List<ReceivedFrame> bulkRecords() {
            synchronized (bulkReceived) {
                return new ArrayList<>(bulkReceived);
            }
        }

        List<ReceivedFrame> realtimeRecords() {
            synchronized (realtimeReceived) {
                return new ArrayList<>(realtimeReceived);
            }
        }

        MultiStreamRelay.SpillMetrics latestMetrics() {
            return latest.get();
        }

        long peakPendingBytes() {
            return peakPendingBytes.get();
        }

        long peakPendingFrames() {
            return peakPendingFrames.get();
        }

        long peakTotalFileBytes() {
            return peakTotalFileBytes.get();
        }

        long peakMaxFileBytes() {
            return peakMaxFileBytes.get();
        }

        boolean remoteAborted() {
            return remoteAborted.get();
        }

        /** Waits until the observer reports at least min appended frames. */
        boolean awaitSpillAppended(long minAppendedFrames, long timeoutMillis) throws InterruptedException {
            return awaitCondition(() -> latest.get().appendedFrames() >= minAppendedFrames,
                    timeoutMillis, "spill appendedFrames >= " + minAppendedFrames);
        }

        boolean awaitBulkReceived(int target, long timeoutMillis) throws InterruptedException {
            return awaitCondition(() -> bulkReceived.size() >= target,
                    timeoutMillis, "BULK received >= " + target);
        }

        boolean awaitRealtimeReceived(int target, long timeoutMillis) throws InterruptedException {
            return awaitCondition(() -> realtimeReceived.size() >= target,
                    timeoutMillis, "REALTIME received >= " + target);
        }

        void awaitBulkEof(long timeoutMillis) throws InterruptedException {
            awaitConsumerEof(bulkConsumer, bulkConsumerFailure, bulkEof, "BULK", timeoutMillis);
        }

        void awaitRealtimeEof(long timeoutMillis) throws InterruptedException {
            awaitConsumerEof(realtimeConsumer, realtimeConsumerFailure, realtimeEof, "REALTIME", timeoutMillis);
        }

        private void awaitConsumerEof(Thread thread, AtomicReference<Throwable> failure,
                                      AtomicBoolean eof, String label, long timeoutMillis) throws InterruptedException {
            thread.join(timeoutMillis);
            if (thread.isAlive()) {
                throw new AssertionError("timed out waiting for " + label + " consumer EOF; latest=" + latest.get());
            }
            Throwable consumerFailure = failure.get();
            if (consumerFailure != null) {
                throw new AssertionError(label + " consumer failed: " + consumerFailure, consumerFailure);
            }
            if (!eof.get()) {
                throw new AssertionError(label + " consumer ended without observing EOF");
            }
        }

        boolean awaitPump(long timeoutMillis) throws Exception {
            try {
                return pumpFuture.get(timeoutMillis, TimeUnit.MILLISECONDS);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof Exception exception) {
                    throw exception;
                }
                throw new AssertionError("pump threw " + cause, cause);
            }
        }

        private static boolean awaitCondition(BooleanSupplier condition, long timeoutMillis, String description)
                throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (System.nanoTime() < deadline) {
                if (condition.getAsBoolean()) {
                    return true;
                }
                Thread.sleep(2L);
            }
            return condition.getAsBoolean();
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            bulkOutput.releaseAll();
            closeRemoteWriters();
            for (Socket socket : peerSockets.values()) {
                closeQuietly(socket);
            }
            closeQuietly(localPeer);
            closeQuietly(localRelay);
            closeQuietly(localServer);
            pumpExecutor.shutdownNow();
        }
    }
}

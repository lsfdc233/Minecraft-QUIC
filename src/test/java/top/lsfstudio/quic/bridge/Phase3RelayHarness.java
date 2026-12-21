package top.lsfstudio.quic.bridge;

import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Minimal loopback-socket + piped-remote-stream harness for the Phase 3 final acceptance tests.
 * Every per-stream relay output is a {@link RecordingOutput}: writes are recorded as whole wire
 * frames and, unless released, block deterministically so tests can control writer progress.
 */
final class Phase3RelayHarness implements AutoCloseable {
    final ProtocolLimits limits;
    final ServerSocket serverSocket;
    final Socket localPeer;
    final Socket localRelay;
    final EnumMap<StreamType, FrameInputStream> readers = new EnumMap<>(StreamType.class);
    final EnumMap<StreamType, RecordingOutput> outputs = new EnumMap<>(StreamType.class);
    /** Same RecordingOutput instances typed as OutputStream for {@code MultiStreamRelay.pump}. */
    final EnumMap<StreamType, OutputStream> pumpOutputs = new EnumMap<>(StreamType.class);
    final EnumMap<StreamType, PipedOutputStream> remoteWriters = new EnumMap<>(StreamType.class);
    final AtomicBoolean remoteAborted = new AtomicBoolean(false);
    final CountDownLatch abortLatch = new CountDownLatch(1);

    Phase3RelayHarness() throws IOException {
        this(ProtocolLimits.PACKET_TRANSPORT);
    }

    Phase3RelayHarness(ProtocolLimits limits) throws IOException {
        this.limits = Objects.requireNonNull(limits, "limits");
        serverSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        localPeer = new Socket("127.0.0.1", serverSocket.getLocalPort());
        localRelay = serverSocket.accept();
        localPeer.setTcpNoDelay(true);
        localRelay.setTcpNoDelay(true);
        for (StreamType type : StreamType.values()) {
            PipedInputStream readerIn = new PipedInputStream(64 * 1024);
            PipedOutputStream remoteWriter = new PipedOutputStream(readerIn);
            remoteWriters.put(type, remoteWriter);
            readers.put(type, new FrameInputStream(readerIn, limits));
            RecordingOutput output = new RecordingOutput(); // default: writes block until released
            outputs.put(type, output);
            pumpOutputs.put(type, output);
        }
    }

    Runnable abortAction() {
        return () -> {
            remoteAborted.set(true);
            abortLatch.countDown();
            for (PipedOutputStream writer : remoteWriters.values()) {
                try {
                    writer.close();
                } catch (IOException ignored) {
                }
            }
        };
    }

    /** Releases every stream output so normal (unblocked) writers can run. */
    void releaseAllOutputs() {
        for (RecordingOutput output : outputs.values()) {
            output.releaseAll();
        }
    }

    void closeRemoteWriters() {
        for (PipedOutputStream writer : remoteWriters.values()) {
            try {
                writer.close();
            } catch (IOException ignored) {
            }
        }
    }

    byte[] encode(Frame frame) {
        try {
            return FrameCodec.encode(frame, limits);
        } catch (Exception e) {
            throw new AssertionError("cannot encode " + frame, e);
        }
    }

    @Override
    public void close() {
        closeRemoteWriters();
        for (RecordingOutput output : outputs.values()) {
            output.close();
        }
        try {
            localPeer.close();
        } catch (IOException ignored) {
        }
        try {
            localRelay.close();
        } catch (IOException ignored) {
        }
        try {
            serverSocket.close();
        } catch (IOException ignored) {
        }
    }

    /**
     * In-memory blocking output. Each write must carry exactly one relay frame; bytes are copied
     * before the permit is consumed so tests can decode the actual writer output afterwards.
     */
    static final class RecordingOutput extends OutputStream {
        private static final long UNLIMITED = Long.MAX_VALUE / 4;
        private final Object lock = new Object();
        private long permits;
        private boolean closed;
        private CountDownLatch firstBlockEntered = new CountDownLatch(1);
        private final List<byte[]> frames = new ArrayList<>();

        RecordingOutput() {
            this.permits = 0L; // blocked until a test releases permits
        }

        /** Blocks all further writes and returns the latch counted down when a writer actually blocks. */
        CountDownLatch blockWrites() {
            synchronized (lock) {
                if (permits != 0L) {
                    permits = 0L;
                    firstBlockEntered = new CountDownLatch(1);
                }
                return firstBlockEntered;
            }
        }

        CountDownLatch firstBlockEntered() {
            synchronized (lock) {
                return firstBlockEntered;
            }
        }

        void allowWrites(int count) {
            if (count <= 0) {
                return;
            }
            synchronized (lock) {
                if (permits != UNLIMITED) {
                    permits = Math.min(UNLIMITED, permits + count);
                }
                lock.notifyAll();
            }
        }

        void releaseAll() {
            synchronized (lock) {
                permits = UNLIMITED;
                lock.notifyAll();
            }
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            byte[] copy = Arrays.copyOfRange(bytes, offset, offset + length);
            synchronized (lock) {
                while (permits == 0L && !closed) {
                    firstBlockEntered.countDown();
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted while waiting for recording-output permit", e);
                    }
                }
                if (closed) {
                    throw new IOException("recording output is closed");
                }
                if (permits != UNLIMITED) {
                    permits--;
                }
                frames.add(copy);
                lock.notifyAll();
            }
        }

        @Override
        public void flush() {
            // write() stores the complete frame; nothing to flush.
        }

        @Override
        public void close() {
            synchronized (lock) {
                closed = true;
                lock.notifyAll();
            }
        }

        int frameCount() {
            synchronized (lock) {
                return frames.size();
            }
        }

        List<byte[]> frames() {
            synchronized (lock) {
                return new ArrayList<>(frames);
            }
        }

        List<Frame> decodedFrames(ProtocolLimits limits) throws Exception {
            List<Frame> decoded = new ArrayList<>();
            for (byte[] wire : frames()) {
                decoded.add(FrameCodec.decode(wire, limits));
            }
            return decoded;
        }

        boolean awaitFrames(int count, long timeoutMillis) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            synchronized (lock) {
                while (frames.size() < count) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0L) {
                        return false;
                    }
                    long millis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining));
                    lock.wait(millis);
                }
                return true;
            }
        }
    }
}

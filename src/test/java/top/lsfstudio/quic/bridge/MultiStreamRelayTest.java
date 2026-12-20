package top.lsfstudio.quic.bridge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure-Java relay tests using piped remote streams and a loopback socket pair. */
class MultiStreamRelayTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;

    private static final class Fixture implements AutoCloseable {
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
            serverSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            localPeer = new Socket("127.0.0.1", serverSocket.getLocalPort());
            localRelay = serverSocket.accept();
            for (StreamType type : StreamType.values()) {
                PipedInputStream readerIn = new PipedInputStream(64 * 1024);
                PipedOutputStream remoteWriter = new PipedOutputStream(readerIn);
                remoteWriters.put(type, remoteWriter);
                readers.put(type, new FrameInputStream(readerIn, LIMITS));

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
}
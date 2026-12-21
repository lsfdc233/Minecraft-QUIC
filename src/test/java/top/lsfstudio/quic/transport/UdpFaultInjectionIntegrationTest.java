package top.lsfstudio.quic.transport;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tech.kwik.core.ConnectionListener;
import tech.kwik.core.ConnectionTerminatedEvent;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Phase 4D: real-UDP (Kwik 0.12.5 over loopback) lifecycle and fault-injection tests.
 *
 * <p>All QUIC datagrams travel through {@link UdpRelayProxy}, a test-only relay whose
 * blackhole mode silently drops every datagram in both directions. The tests verify the
 * actual observable lifecycle instead of assuming that QUIC can resume a Minecraft
 * session: a transient outage may be masked by QUIC retransmission on the SAME connection,
 * while an outage that outlasts the effective idle timeout terminates the connection and
 * any later communication requires a NEW connection (fresh stream, fresh handshake state).
 * Nothing in this class claims that a lost Minecraft Connection/Login can be resumed.</p>
 */
class UdpFaultInjectionIntegrationTest {
    private static final InetAddress LOOPBACK_V4 = loopback();
    private static final String UNUSED_ALPN = "p4d-unused/1";
    private static final String SERVER_WORKER_PREFIX = "p4d-udp-server-worker-";
    private static QuicTls.KeyMaterial identity;

    @BeforeAll
    static void generateIdentity() throws Exception {
        identity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(7));
    }

    // ------------------------------------------------------------------------------------
    // 1. Transient complete UDP blackout: QUIC retransmission recovers the SAME connection.
    // ------------------------------------------------------------------------------------

    @Test
    @Timeout(60)
    void transientCompleteBlackoutDuringExchangeIsRecoveredBySameQuicConnection() throws Exception {
        Duration idle = Duration.ofSeconds(15);
        try (ServerHandle server = startServer(0, idle, Duration.ofSeconds(3));
             UdpRelayProxy proxy = new UdpRelayProxy(server.port());
             ExecutorService io = newIoExecutor("p4d-udp-io")) {
            QuicClientSession session = QuicClientTransport.connect(
                    "127.0.0.1", proxy.port(), identity.pin(), clientOptions(idle));
            TerminationWatch watch = new TerminationWatch();
            session.connection().setConnectionListener(watch);
            try {
                byte[] baseline = "baseline-before-blackout".getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(baseline, roundTrip(io, session, baseline, 15_000), "baseline echo through the relay");
                assertTrue(proxy.forwardedToServer() > 0 && proxy.forwardedToClient() > 0, "traffic must really flow through the proxy");

                byte[] payload = new byte[64 * 1024 + 17];
                new Random(0x4D4C4CL).nextBytes(payload);
                proxy.blackhole();
                Future<byte[]> pending = roundTripAsync(io, session, payload);
                assertTrue(await(Duration.ofSeconds(5), () -> proxy.totalDropped() > 0),
                        "blackhole must actually swallow datagrams while the exchange is in flight: " + proxy);
                Thread.sleep(700);
                assertFalse(pending.isDone(), "a fully blackholed 64 KiB exchange cannot complete before the relay is restored");
                long droppedDuringOutage = proxy.totalDropped();
                assertTrue(droppedDuringOutage >= 2, "both directions should have attempted traffic during the blackout: " + proxy);

                proxy.restore();
                byte[] echoed = pending.get(20, TimeUnit.SECONDS);
                assertArrayEquals(payload, echoed, "QUIC retransmission must deliver the in-flight exchange after UDP recovery");
                assertTrue(session.isOpen(), "a transient outage shorter than the idle timeout must not replace the connection");
                assertEquals(0, watch.count.get(), "no termination event is expected for the transient blackout");
                assertTrue(proxy.forwardedToClient() > 0, "replies must flow again after restore: " + proxy);

                byte[] after = "after-transient-blackout".getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(after, roundTrip(io, session, after, 10_000), "same connection remains usable after recovery");
                System.out.println("[p4d-udp] transient blackout recovered on same session; dropped=" + droppedDuringOutage
                        + " proxy=" + proxy);
            } finally {
                session.close();
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // 2. One-way intermittent loss (server replies dropped): in-flight exchange still lands.
    // ------------------------------------------------------------------------------------

    @Test
    @Timeout(60)
    void intermittentOneWayLossWindowsStillCompleteExchangeOnSameSession() throws Exception {
        Duration idle = Duration.ofSeconds(12);
        try (ServerHandle server = startServer(0, idle, Duration.ofSeconds(3));
             UdpRelayProxy proxy = new UdpRelayProxy(server.port());
             ExecutorService io = newIoExecutor("p4d-udp-io")) {
            QuicClientSession session = QuicClientTransport.connect(
                    "127.0.0.1", proxy.port(), identity.pin(), clientOptions(idle));
            TerminationWatch watch = new TerminationWatch();
            session.connection().setConnectionListener(watch);
            try {
                byte[] baseline = "flap-baseline".getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(baseline, roundTrip(io, session, baseline, 10_000));

                byte[] payload = new byte[32 * 1024 + 3];
                new Random(0x464C4150L).nextBytes(payload);
                // Start with replies dropped, then alternate short drop/pass windows. Client->server
                // data continues to be delivered; ACKs/replies are lost and retransmitted later.
                proxy.dropServerToClient(true);
                Future<byte[]> pending = roundTripAsync(io, session, payload);
                assertTrue(await(Duration.ofSeconds(5), () -> proxy.droppedToClient() > 0),
                        "server-to-client datagrams must be dropped during the loss window: " + proxy);
                for (int cycle = 0; cycle < 4; cycle++) {
                    Thread.sleep(160);
                    proxy.dropServerToClient(false);
                    Thread.sleep(160);
                    proxy.dropServerToClient(true);
                }
                Thread.sleep(160);
                proxy.dropServerToClient(false);
                byte[] echoed = pending.get(20, TimeUnit.SECONDS);
                assertArrayEquals(payload, echoed, "intermittent one-way loss must not corrupt or lose the exchange");
                assertTrue(session.isOpen(), "intermittent short loss windows must not tear the connection down");
                assertEquals(0, watch.count.get(), "no termination event expected for intermittent loss");
                byte[] after = "after-flapping-loss".getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(after, roundTrip(io, session, after, 10_000));
                System.out.println("[p4d-udp] intermittent one-way loss recovered on same session; droppedToClient="
                        + proxy.droppedToClient() + " proxy=" + proxy);
            } finally {
                session.close();
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // 3. Complete blackout longer than idle timeout: old session dies; recovery needs a new one.
    // ------------------------------------------------------------------------------------

    @Test
    @Timeout(90)
    void completeBlackoutEndsOldSessionByIdleTimeoutAndRecoveryNeedsFreshConnection() throws Exception {
        Duration idle = Duration.ofMillis(1_200);
        try (ServerHandle server = startServer(0, idle, Duration.ofSeconds(3));
             UdpRelayProxy proxy = new UdpRelayProxy(server.port());
             ExecutorService io = newIoExecutor("p4d-udp-io")) {
            QuicClientSession oldSession = QuicClientTransport.connect(
                    "127.0.0.1", proxy.port(), identity.pin(), clientOptions(idle));
            TerminationWatch oldWatch = new TerminationWatch();
            oldSession.connection().setConnectionListener(oldWatch);
            try {
                byte[] baseline = "before-outage".getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(baseline, roundTrip(io, oldSession, baseline, 10_000));
                assertEquals(1, server.acceptedStreams.get());

                proxy.blackhole();
                long outageStart = System.nanoTime();
                // Heartbeats make the blackhole observable: without any attempted traffic the session
                // could time out simply because it was idle, proving nothing about the injected fault.
                int heartbeats = pulseUntilClosed(oldSession, Duration.ofSeconds(20));
                assertTrue(heartbeats > 0, "the client must attempt heartbeat traffic during the blackout");
                assertTrue(await(Duration.ofSeconds(5), () -> proxy.droppedToServer() > 0),
                        "the blackhole must actually drop heartbeat datagrams, not merely idle: " + proxy);
                assertTrue(await(Duration.ofSeconds(20), () -> !oldSession.isOpen()),
                        "idle timeout must end the QUIC connection after a UDP blackout (proxy=" + proxy + ")");
                long closeMillis = Duration.ofNanos(System.nanoTime() - outageStart).toMillis();
                assertTrue(oldWatch.latch.await(5, TimeUnit.SECONDS), "the client connection listener must observe termination");
                assertEquals(1, oldWatch.count.get(), "termination event must be delivered exactly once");
                assertTrue(oldWatch.event.closeReason() == ConnectionTerminatedEvent.CloseReason.IdleTimeout
                                || oldWatch.event.closeReason() == ConnectionTerminatedEvent.CloseReason.ConnectionLost,
                        "blackout termination should be an idle/lost classification, got " + oldWatch.event.closeReason());
                assertTrue(closeMillis >= idle.toMillis(),
                        "termination must not happen before the configured idle timeout elapsed; closeMillis="
                                + closeMillis + ", idle=" + idle.toMillis());
                System.out.println("[p4d-udp] blackout closed client session in " + closeMillis + " ms; reason="
                        + oldWatch.event.closeReason() + "; heartbeats=" + heartbeats
                        + "; droppedToServer=" + proxy.droppedToServer());

                // After the connection is gone, the old stream must fail fast (no indefinite hang).
                IOException readFailure = awaitStreamReadFailure(io, oldSession);
                assertInstanceOf(IOException.class, readFailure);
                assertThrows(IOException.class, () -> oldSession.stream().getOutputStream().write(new byte[]{1}),
                        "writing to an idle-timed-out connection must fail, not silently succeed");
                assertTrue(await(Duration.ofSeconds(20), () -> server.closeCallbacks.get() >= 1),
                        "the server must also observe its connection terminating after the outage");
                assertEquals(1, server.closeCallbacks.get());

                // Restore the network: the old session must NOT come back to life.
                proxy.restore();
                Thread.sleep(250);
                assertFalse(oldSession.isOpen(), "a terminated QUIC connection must not resume after UDP recovery");
                assertThrows(IOException.class, () -> oldSession.stream().getOutputStream().write(new byte[]{2}));
                assertEquals(1, oldWatch.count.get(), "no duplicate termination event after recovery");

                byte[] recovery = "fresh-connection-after-outage".getBytes(StandardCharsets.UTF_8);
                try (QuicClientSession fresh = QuicClientTransport.connect(
                        "127.0.0.1", proxy.port(), identity.pin(), clientOptions(idle))) {
                    assertTrue(fresh.isOpen());
                    assertEquals(0, fresh.streamId(), "a brand-new connection starts again at client stream id 0");
                    assertArrayEquals(recovery, roundTrip(io, fresh, recovery, 10_000),
                            "a new connection through the restored UDP path must succeed");
                    assertEquals(2, server.acceptedStreams.get(), "the fresh connection is a new accepted stream");
                    assertArrayEquals("fresh-still-alive".getBytes(StandardCharsets.UTF_8),
                            roundTrip(io, fresh, "fresh-still-alive".getBytes(StandardCharsets.UTF_8), 10_000));
                }
                assertTrue(await(Duration.ofSeconds(10), () -> server.closeCallbacks.get() >= 2),
                        "closing the fresh client must release its server connection too");
                assertEquals(1, oldWatch.count.get(), "the old session remains terminated once and only once");
            } finally {
                oldSession.close();
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // 4. Client changes path: old path blackholed, new path gets a NEW connection.
    // ------------------------------------------------------------------------------------

    @Test
    @Timeout(90)
    void switchingToANewUdpPathReconnectsWithNewConnectionAndOldPathSessionStaysDead() throws Exception {
        Duration idle = Duration.ofMillis(1_200);
        try (ServerHandle server = startServer(0, idle, Duration.ofSeconds(3));
             UdpRelayProxy oldPath = new UdpRelayProxy(server.port());
             ExecutorService io = newIoExecutor("p4d-udp-io")) {
            QuicClientSession oldSession = QuicClientTransport.connect(
                    "127.0.0.1", oldPath.port(), identity.pin(), clientOptions(idle));
            TerminationWatch oldWatch = new TerminationWatch();
            oldSession.connection().setConnectionListener(oldWatch);
            try {
                assertArrayEquals("old-path-baseline".getBytes(StandardCharsets.UTF_8),
                        roundTrip(io, oldSession, "old-path-baseline".getBytes(StandardCharsets.UTF_8), 10_000));
                long oldPathRepliesBeforeBlackhole = oldPath.forwardedToClient();
                oldPath.blackhole();
                long outageStart = System.nanoTime();
                int heartbeats = pulseUntilClosed(oldSession, Duration.ofSeconds(20));
                assertTrue(heartbeats > 0, "the abandoned client must attempt heartbeat traffic during the blackout");
                assertTrue(await(Duration.ofSeconds(5), () -> oldPath.droppedToServer() > 0),
                        "the old path blackhole must actually drop heartbeat datagrams, not merely idle: " + oldPath);
                assertTrue(await(Duration.ofSeconds(20), () -> !oldSession.isOpen()),
                        "after the old network path disappears the old connection must time out");
                long closeMillis = Duration.ofNanos(System.nanoTime() - outageStart).toMillis();
                assertTrue(oldWatch.latch.await(5, TimeUnit.SECONDS),
                        "the client connection listener must observe the old connection terminating");
                assertEquals(1, oldWatch.count.get(), "old session termination must be delivered exactly once");
                assertTrue(oldWatch.event.closeReason() == ConnectionTerminatedEvent.CloseReason.IdleTimeout
                                || oldWatch.event.closeReason() == ConnectionTerminatedEvent.CloseReason.ConnectionLost,
                        "blackout termination should be an idle/lost classification, got " + oldWatch.event.closeReason());
                assertTrue(closeMillis >= idle.toMillis(),
                        "termination must not happen before the configured idle timeout elapsed; closeMillis="
                                + closeMillis + ", idle=" + idle.toMillis());
                System.out.println("[p4d-udp] switched path: old blackholed session closed in " + closeMillis
                        + " ms; reason=" + oldWatch.event.closeReason() + "; heartbeats=" + heartbeats
                        + "; droppedToServer=" + oldPath.droppedToServer());
                assertTrue(await(Duration.ofSeconds(20), () -> server.closeCallbacks.get() >= 1),
                        "server must release the connection of the abandoned path");

                try (UdpRelayProxy newPath = new UdpRelayProxy(server.port())) {
                    byte[] payload = "new-path-session".getBytes(StandardCharsets.UTF_8);
                    try (QuicClientSession fresh = QuicClientTransport.connect(
                            "127.0.0.1", newPath.port(), identity.pin(), clientOptions(idle))) {
                        assertTrue(fresh.isOpen());
                        assertArrayEquals(payload, roundTrip(io, fresh, payload, 10_000),
                                "a new connection over the alternate path must work");
                        assertTrue(newPath.forwardedToServer() > 0 && newPath.forwardedToClient() > 0,
                                "the fresh connection has to flow through the new path proxy: " + newPath);
                        assertEquals(oldPathRepliesBeforeBlackhole, oldPath.forwardedToClient(),
                                "the abandoned path must not deliver replies after the switch");

                        // Restoring the old path must not revive the old session or disturb the new one.
                        oldPath.restore();
                        assertFalse(oldSession.isOpen());
                        assertThrows(IOException.class, () -> oldSession.stream().getOutputStream().write(new byte[]{1}));
                        assertArrayEquals("new-path-after-old-path-restored".getBytes(StandardCharsets.UTF_8),
                                roundTrip(io, fresh, "new-path-after-old-path-restored".getBytes(StandardCharsets.UTF_8), 10_000));
                        assertEquals(1, oldWatch.count.get(), "old session was terminated once");
                    }
                    assertTrue(await(Duration.ofSeconds(10), () -> server.closeCallbacks.get() >= 2));
                }
            } finally {
                oldSession.close();
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // 5. Server stop + restart on the same UDP port cleans up threads/sockets and serves again.
    // ------------------------------------------------------------------------------------

    @Test
    @Timeout(90)
    void serverStopAndRestartOnSameUdpPortReleasesOldSessionThreadsAndSockets() throws Exception {
        Duration idle = Duration.ofSeconds(15);
        Set<Long> baselineThreads = livePlatformThreadIds();
        List<String> leftoverThreads;
        int port;
        ServerHandle first = startServer(0, idle, Duration.ofSeconds(3));
        port = first.port();
        QuicClientSession oldSession = null;
        TerminationWatch oldWatch = new TerminationWatch();
        ExecutorService io = newIoExecutor("p4d-udp-io");
        try {
            QuicClientSession connected = QuicClientTransport.connect("127.0.0.1", port, identity.pin(), clientOptions(idle));
            oldSession = connected;
            connected.connection().setConnectionListener(oldWatch);
            byte[] payload = "before-server-stop".getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(payload, roundTrip(io, connected, payload, 10_000));
            assertEquals(1, first.acceptedStreams.get());

            first.close(); // transport.close() then executor.shutdownNow() - the normal stop path
            assertTrue(first.transport.isClosed());
            assertTrue(first.executor.awaitTermination(10, TimeUnit.SECONDS),
                    "the server's stream executor must terminate after stop");
            assertTrue(await(Duration.ofSeconds(10), () -> !connected.isOpen()),
                    "stopping the server must close an active client connection without hanging");
            assertTrue(oldWatch.latch.await(5, TimeUnit.SECONDS), "client must observe the server stop");
            assertTrue(await(Duration.ofSeconds(15), () -> serverWorkerThreads().isEmpty()),
                    "server stop must not leave stream handler threads behind: " + serverWorkerThreads());
            assertTrue(await(Duration.ofSeconds(15), () -> newKwikThreads(baselineThreads).isEmpty()),
                    "server stop and client termination must not leave QUIC threads behind: " + newKwikThreads(baselineThreads));
            assertTrue(await(Duration.ofSeconds(5), () -> first.closeCallbacks.get() >= 1),
                    "the server connection-close callback must fire while stopping");
            try (DatagramSocket rebound = new DatagramSocket(new InetSocketAddress(LOOPBACK_V4, port))) {
                assertTrue(rebound.isBound(), "the UDP port must be released after server stop");
            }
            awaitStreamReadFailure(io, connected);

            // Restart a brand new endpoint on exactly the same UDP port and identity.
            try (ServerHandle second = startServer(port, idle, Duration.ofSeconds(3))) {
                assertEquals(port, second.port());
                byte[] restarted = "after-server-restart".getBytes(StandardCharsets.UTF_8);
                try (QuicClientSession fresh = QuicClientTransport.connect(
                        "127.0.0.1", port, identity.pin(), clientOptions(idle))) {
                    assertTrue(fresh.isOpen());
                    assertEquals(0, fresh.streamId(), "the restarted server serves a fresh QUIC connection");
                    assertArrayEquals(restarted, roundTrip(io, fresh, restarted, 10_000));
                    assertEquals(1, second.acceptedStreams.get());
                }
                assertTrue(await(Duration.ofSeconds(10), () -> second.closeCallbacks.get() == 1),
                        "the fresh client's close must reach the restarted server's listener");
            }
            assertTrue(await(Duration.ofSeconds(15), () -> serverWorkerThreads().isEmpty()),
                    "no server worker threads may survive the final stop: " + serverWorkerThreads());
            assertTrue(await(Duration.ofSeconds(15), () -> newKwikThreads(baselineThreads).isEmpty()),
                    "threads created by this test must terminate: " + newKwikThreads(baselineThreads));
            leftoverThreads = newKwikThreads(baselineThreads);
            assertTrue(leftoverThreads.isEmpty(), "threads created by this test must terminate: " + leftoverThreads);
            try (DatagramSocket rebound = new DatagramSocket(new InetSocketAddress(LOOPBACK_V4, port))) {
                assertTrue(rebound.isBound(), "the UDP port must be released again after the final stop");
            }
            assertEquals(1, oldWatch.count.get(), "the old client connection was terminated exactly once");
        } finally {
            if (oldSession != null) {
                oldSession.close();
            }
            first.close();
            io.shutdownNow();
        }
    }

    // ------------------------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------------------------

    private static QuicClientOptions clientOptions(Duration idleTimeout) {
        return QuicClientOptions.builder()
                .connectTimeout(Duration.ofSeconds(3))
                .idleTimeout(idleTimeout)
                .build();
    }

    private static InetAddress loopback() {
        try {
            return InetAddress.getByName("127.0.0.1");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static ExecutorService newIoExecutor(String name) {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name(name + "-", 0).factory());
    }

    private static boolean await(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(25);
        }
        return condition.getAsBoolean();
    }

    /**
     * Sends a small ack-eliciting heartbeat on the session stream every 100 ms until the
     * session is no longer open or the limit elapses. This makes the blackhole tests prove
     * the session was actively trying to transmit through the blackhole instead of merely
     * reaching an idle timeout with no traffic at all. Returns the number of write attempts.
     */
    private static int pulseUntilClosed(QuicClientSession session, Duration limit) throws InterruptedException {
        OutputStream out = session.stream().getOutputStream();
        long deadline = System.nanoTime() + limit.toNanos();
        int pulses = 0;
        while (session.isOpen() && System.nanoTime() < deadline) {
            try {
                out.write(0x2A);
                out.flush();
                pulses++;
            } catch (IOException alreadyClosed) {
                break;
            }
            Thread.sleep(100);
        }
        return pulses;
    }

    /** Half-duplex stream: concurrent writer + exact-length reader. The output is NOT closed. */
    private static byte[] roundTrip(ExecutorService io, QuicClientSession session, byte[] payload, long timeoutMillis)
            throws Exception {
        return roundTripAsync(io, session, payload).get(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    private static Future<byte[]> roundTripAsync(ExecutorService io, QuicClientSession session, byte[] payload) {
        return io.submit(() -> {
            Future<?> writer = io.submit(() -> {
                OutputStream out = session.stream().getOutputStream();
                for (int offset = 0; offset < payload.length; offset += 8 * 1024) {
                    out.write(payload, offset, Math.min(8 * 1024, payload.length - offset));
                }
                out.flush();
                return null;
            });
            try {
                byte[] echoed = session.stream().getInputStream().readNBytes(payload.length);
                writer.get(20, TimeUnit.SECONDS);
                return echoed;
            } catch (ExecutionException writerFailure) {
                Throwable cause = writerFailure.getCause();
                if (cause instanceof Exception exception) {
                    throw exception;
                }
                throw writerFailure;
            }
        });
    }

    private static IOException awaitStreamReadFailure(ExecutorService io, QuicClientSession session) throws Exception {
        Future<Integer> read = io.submit(() -> session.stream().getInputStream().read());
        try {
            read.get(5, TimeUnit.SECONDS);
            fail("expected the aborted stream read to fail, but it returned normally");
            throw new AssertionError("unreachable");
        } catch (ExecutionException failure) {
            assertInstanceOf(IOException.class, failure.getCause(), "stream read after termination must fail with IOException");
            return (IOException) failure.getCause();
        } finally {
            read.cancel(true);
        }
    }

    private static ServerHandle startServer(int port, Duration idleTimeout, Duration handshakeTimeout) throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, SERVER_WORKER_PREFIX + "stream-handler");
            thread.setDaemon(true);
            return thread;
        });
        ServerHandle handle = new ServerHandle(executor);
        try {
            handle.transport = QuicServerTransport.builder()
                    .port(port)
                    .bindAddress(LOOPBACK_V4)
                    .alpn(UNUSED_ALPN)
                    .keyMaterial(identity)
                    .executor(executor)
                    // validate() requires the legacy handler even when the DEFAULT_ALPN is served by
                    // the connection-aware handler below (which gives us onConnectionClosed).
                    .streamHandler(stream -> { throw new AssertionError("unused legacy ALPN handler called"); })
                    .additionalProtocol(QuicServerTransport.DEFAULT_ALPN, new QuicServerTransport.ConnectionStreamHandler() {
                        @Override
                        public void accept(QuicConnection connection, QuicStream stream) {
                            handle.acceptedStreams.incrementAndGet();
                            echo(stream);
                        }

                        @Override
                        public void onConnectionClosed(QuicConnection connection) {
                            handle.closeCallbacks.incrementAndGet();
                        }
                    })
                    .handshakeTimeout(handshakeTimeout)
                    .idleTimeout(idleTimeout)
                    .start();
            return handle;
        } catch (Throwable failure) {
            executor.shutdownNow();
            throw failure;
        }
    }

    private static void echo(QuicStream stream) {
        try {
            InputStream in = stream.getInputStream();
            OutputStream out = stream.getOutputStream();
            byte[] buffer = new byte[32 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                out.flush();
            }
        } catch (IOException expectedOnClose) {
            // The connection going away is the normal end of this echo handler.
        }
    }

    private static Set<Long> livePlatformThreadIds() {
        Set<Long> ids = new HashSet<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            ids.add(thread.threadId());
        }
        return ids;
    }

    private static List<String> serverWorkerThreads() {
        List<String> names = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith(SERVER_WORKER_PREFIX)) {
                names.add(thread.getName());
            }
        }
        return names;
    }

    /** Platform threads created after the baseline snapshot whose name belongs to Kwik or our harness. */
    private static List<String> newKwikThreads(Set<Long> baselineIds) {
        List<String> names = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (!thread.isAlive() || baselineIds.contains(thread.threadId())) {
                continue;
            }
            String name = thread.getName();
            if (name.startsWith("receiver") || name.startsWith("sender") || name.startsWith("idle-timer")
                    || name.startsWith("callbacks-") || name.startsWith("datagram-frame-handler")
                    || name.startsWith("scheduler") || name.startsWith("loss-detection")
                    || name.startsWith("server receive loop") || name.startsWith("server connector shared executor")
                    || name.startsWith("p4d-udp-")) {
                names.add(name + "#" + thread.threadId());
            }
        }
        return names;
    }

    private static final class ServerHandle implements AutoCloseable {
        final ExecutorService executor;
        final AtomicInteger acceptedStreams = new AtomicInteger();
        final AtomicInteger closeCallbacks = new AtomicInteger();
        volatile QuicServerTransport transport;

        ServerHandle(ExecutorService executor) {
            this.executor = executor;
        }

        int port() {
            return transport.port();
        }

        @Override
        public void close() {
            QuicServerTransport current = transport;
            if (current != null) {
                current.close();
            }
            executor.shutdownNow();
        }
    }

    private static final class TerminationWatch implements ConnectionListener {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicInteger count = new AtomicInteger();
        volatile ConnectionTerminatedEvent event;

        @Override
        public void disconnected(ConnectionTerminatedEvent event) {
            this.event = event;
            count.incrementAndGet();
            latch.countDown();
        }
    }
}

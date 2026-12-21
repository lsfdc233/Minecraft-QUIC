package top.lsfstudio.quic.transport;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import top.lsfstudio.quic.backpressure.LsfSpillPolicy;
import top.lsfstudio.quic.bridge.MultiStreamRelay;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;
import top.lsfstudio.quic.stream.LsfServerStreamGroup;
import top.lsfstudio.quic.stream.LsfStreamContext;
import top.lsfstudio.quic.stream.LsfStreamManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 4D: the production MultiStreamRelay pump wired to REAL Kwik QUIC streams over loopback
 * UDP (through the production ALPN lsf-quic/3 and real local TCP sockets standing in for the
 * Minecraft connection). No Minecraft classes are involved, but the same relay code path that
 * the client/server bridges use is driven end-to-end.
 *
 * <p>Covered failure/cleanup paths: UDP blackhole outlasting the idle timeout, a lone partial
 * FIN, a single-stream Stream Reset, and a local clean disconnect (player Disconnect shape).
 * In every case the relay must terminate with bounded time, close its local socket, release the
 * QUIC session/group and delete its spill files/threads. A fresh QUIC connection afterwards
 * starts from new handshake state; this is NOT resumption of a Minecraft session.</p>
 */
class MultiStreamRelayOverUdpLifecycleTest {
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;
    private static final InetAddress LOOPBACK_V4 = loopback();
    private static QuicTls.KeyMaterial identity;

    @BeforeAll
    static void generateIdentity() throws Exception {
        identity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(7));
    }

    @Test
    @Timeout(120)
    void udpBlackholeFailsBothRealRelaysCleansSpillThreadsGroupsThenFreshSessionWorks(@TempDir Path tempDir)
            throws Exception {
        Path spillBase = Files.createDirectory(tempDir.resolve("spill"));
        LsfSpillPolicy policy = LsfSpillPolicy.enabled(spillBase, 64 * 1024, 128 * 1024);
        Duration idle = Duration.ofMillis(2_000);
        Set<Long> baselineThreads = livePlatformThreadIds();
        try (P4dMultiStreamServer server = new P4dMultiStreamServer(identity, 0, idle);
             UdpRelayProxy proxy = new UdpRelayProxy(server.transport.port());
             ExecutorService io = newIoExecutor("p4d-relay-io")) {
            QuicMultiStreamSession session = connect(server, proxy.port(), idle);
            byte[] oldNonce = session.manager().connectionNonce();
            LsfServerStreamGroup group = awaitReadyGroup(server);
            RelayRun relays = new RelayRun(session, group, policy);
            try {
                Frame control = frame(StreamType.CONTROL, 2L, 0x01, "control-through-real-relays");
                assertEquals(control, relays.exchange(control), "CONTROL must round-trip through the real relay pair");
                Frame bulk = frame(StreamType.BULK, 2L, 0x02, "bulk-through-real-relays");
                assertEquals(bulk, relays.exchange(bulk), "BULK must round-trip through the real relay pair");
                assertTrue(proxy.forwardedToServer() > 0 && proxy.forwardedToClient() > 0,
                        "all traffic must pass the controllable UDP proxy: " + proxy);
                assertFalse(relays.clientPump.isDone(), "client relay must still be running before the outage");
                assertFalse(relays.serverPump.isDone(), "server relay must still be running before the outage");
                assertFalse(relayThreads().isEmpty(), "relay threads should be alive while relaying");
                assertTrue(await(Duration.ofSeconds(5), () -> spillEntries(spillBase) == 2),
                        "both relays should have an OPEN spill session directory while running, entries="
                                + spillEntries(spillBase));

                proxy.blackhole();
                long outageStart = System.nanoTime();
                // Keep trying to use the session during the outage (a heartbeat frame from the
                // Minecraft-like side). Its QUIC packets are swallowed by the proxy, proving the
                // blackhole is active; without the blackhole this traffic would keep the session alive.
                relays.sendWithoutWaiting(frame(StreamType.BULK, 3L, 0x04, "heartbeat-during-blackhole"));
                assertTrue(await(Duration.ofSeconds(10), () -> proxy.totalDropped() > 0),
                        "the blackhole must swallow the heartbeat's QUIC datagrams: " + proxy);
                boolean clientFailed = relays.clientPump.get(25, TimeUnit.SECONDS);
                boolean serverFailed = relays.serverPump.get(25, TimeUnit.SECONDS);
                long elapsedMs = Duration.ofNanos(System.nanoTime() - outageStart).toMillis();
                System.out.println("[p4d-relay-udp] blackhole ended both real relays in " + elapsedMs
                        + " ms; proxy=" + proxy);
                assertTrue(clientFailed, "a blackhole outlasting the idle timeout must fail the client relay");
                assertTrue(serverFailed, "a blackhole outlasting the idle timeout must fail the server relay");
                assertTrue(proxy.totalDropped() > 0, "the blackhole must actually have swallowed datagrams: " + proxy);
                assertTrue(relays.clientAborted.get(), "client relay failure must invoke remoteAbort (session close)");
                assertTrue(relays.serverAborted.get(), "server relay failure must invoke remoteAbort (group close)");
                assertFalse(session.isOpen(), "the QUIC session must be closed after the relay failed");
                assertTrue(await(Duration.ofSeconds(10), () -> server.distinctCloseEvents() == 1),
                        "server must report exactly one closed connection; distinct=" + server.distinctCloseEvents());
                assertTrue(await(Duration.ofSeconds(5), () -> server.groups.isEmpty()),
                        "the server group registry must be empty after cleanup");
                assertTrue(group.isClosed(), "server group must be closed");
                assertEquals(LsfStreamManager.State.CLOSED, group.manager().state());
                for (LsfStreamContext context : group.manager().contexts()) {
                    assertEquals(LsfStreamContext.State.CLOSED, context.state(), "context " + context.streamType());
                }
                assertTrue(awaitPeerEof(relays.clientPeer()),
                        "the Minecraft-side local socket must observe EOF when the client relay fails");
                assertTrue(relays.echoDone.await(10, TimeUnit.SECONDS),
                        "the backend echo reader must observe EOF when the server relay closes its local socket");
                assertTrue(await(Duration.ofSeconds(10), () -> spillEntries(spillBase) == 0),
                        "spill session directories/files must be deleted after a failed relay: " + spillEntries(spillBase));
                assertTrue(await(Duration.ofSeconds(10), () -> relayThreads().isEmpty()),
                        "all relay threads must terminate after a failed relay: " + relayThreads());
                relays.close();

                // Recovery: only a NEW QUIC connection works, never the old one or its old state.
                proxy.restore();
                try (QuicMultiStreamSession fresh = connect(server, proxy.port(), idle)) {
                    assertFalse(Arrays.equals(oldNonce, fresh.manager().connectionNonce()),
                            "a fresh connection gets a new connection nonce; old dependency/sequence state cannot be reused");
                    LsfServerStreamGroup freshGroup = awaitReadyGroup(server);
                    assertNotSame(group, freshGroup);
                    assertEquals(2L, fresh.manager().context(StreamType.CONTROL).expectedInboundSequence(),
                            "fresh per-stream sequence state starts again at handshake+1");
                    Frame probe = frame(StreamType.CONTROL, 2L, 0x03, "fresh-session-after-outage");
                    fresh.writeFrame(probe);
                    assertEquals(probe, readFrame(io, freshGroup.input(StreamType.CONTROL)),
                            "the fresh connection after UDP recovery must carry frames");
                }
                assertTrue(await(Duration.ofSeconds(10), () -> server.distinctCloseEvents() == 2),
                        "the fresh session must also close through the normal server callback");
                assertTrue(await(Duration.ofSeconds(5), () -> server.groups.isEmpty()));
            } finally {
                session.close();
                relays.close();
            }
        }
        assertTrue(await(Duration.ofSeconds(15), () -> newKwikThreads(baselineThreads).isEmpty()),
                "no Kwik/relay threads may survive the blackhole scenario: " + newKwikThreads(baselineThreads));
        assertTrue(workerThreads().isEmpty(), "no server worker threads may survive: " + workerThreads());
    }

    @Test
    @Timeout(120)
    void lonePartialFinOnOneStreamFailsRealRelaysAndCleansUpThenServerStillServesAFreshSession(@TempDir Path tempDir)
            throws Exception {
        Path spillBase = Files.createDirectory(tempDir.resolve("spill"));
        LsfSpillPolicy policy = LsfSpillPolicy.enabled(spillBase, 64 * 1024, 128 * 1024);
        Duration idle = Duration.ofSeconds(15);
        Set<Long> baselineThreads = livePlatformThreadIds();
        try (P4dMultiStreamServer server = new P4dMultiStreamServer(identity, 0, idle);
             ExecutorService io = newIoExecutor("p4d-relay-io")) {
            QuicMultiStreamSession session = connect(server, server.transport.port(), idle);
            byte[] oldNonce = session.manager().connectionNonce();
            LsfServerStreamGroup group = awaitReadyGroup(server);
            RelayRun relays = new RelayRun(session, group, policy);
            try {
                Frame control = frame(StreamType.CONTROL, 2L, 0x11, "control-before-partial-fin");
                assertEquals(control, relays.exchange(control));
                Frame bulk = frame(StreamType.BULK, 2L, 0x12, "bulk-before-partial-fin");
                assertEquals(bulk, relays.exchange(bulk));

                // Only ONE of the five QUIC streams sends FIN; the relay's 500 ms grace window expires.
                session.stream(StreamType.BULK).getOutputStream().close();
                assertTrue(relays.serverPump.get(20, TimeUnit.SECONDS),
                        "a lone partial FIN must fail the server relay after its bounded grace window");
                assertTrue(relays.clientPump.get(20, TimeUnit.SECONDS),
                        "the client relay must fail when the server closes the QUIC connection");
                assertTrue(relays.serverAborted.get(), "server relay failure must abort the group/session");
                assertTrue(relays.clientAborted.get(), "client relay failure must abort its session");
                assertFalse(session.isOpen(), "the session must be closed after the relay failure");
                assertTrue(await(Duration.ofSeconds(10), () -> server.distinctCloseEvents() == 1));
                assertTrue(await(Duration.ofSeconds(5), () -> server.groups.isEmpty()));
                assertTrue(group.isClosed());
                assertEquals(LsfStreamManager.State.CLOSED, group.manager().state());
                assertTrue(awaitPeerEof(relays.clientPeer()));
                assertTrue(relays.echoDone.await(10, TimeUnit.SECONDS));
                assertTrue(await(Duration.ofSeconds(10), () -> spillEntries(spillBase) == 0),
                        "spill files must be removed after the partial FIN failure: " + spillEntries(spillBase));
                assertTrue(await(Duration.ofSeconds(10), () -> relayThreads().isEmpty()),
                        "relay threads must terminate after the partial FIN failure: " + relayThreads());
            } finally {
                session.close();
                relays.close();
            }

            // The same server still accepts a brand-new connection with fresh handshake state.
            try (QuicMultiStreamSession fresh = connect(server, server.transport.port(), idle)) {
                byte[] freshNonce = fresh.manager().connectionNonce();
                assertFalse(Arrays.equals(oldNonce, freshNonce), "new session must not reuse the old nonce/state");
                LsfServerStreamGroup freshGroup = awaitReadyGroup(server);
                assertNotSame(group, freshGroup);
                Frame probe = frame(StreamType.REALTIME, 2L, 0x13, "fresh-after-partial-fin");
                fresh.writeFrame(probe);
                assertEquals(probe, readFrame(io, freshGroup.input(StreamType.REALTIME)));
            }
            assertTrue(await(Duration.ofSeconds(10), () -> server.distinctCloseEvents() == 2));
            assertTrue(await(Duration.ofSeconds(5), () -> server.groups.isEmpty()));
        }
        assertTrue(await(Duration.ofSeconds(15), () -> newKwikThreads(baselineThreads).isEmpty()),
                "no Kwik/relay threads may survive the partial-FIN scenario: " + newKwikThreads(baselineThreads));
        assertTrue(workerThreads().isEmpty());
    }

    @Test
    @Timeout(120)
    void singleStreamResetFailsRealRelaysAndCleansUpThenServerStillServesAFreshSession(@TempDir Path tempDir)
            throws Exception {
        Path spillBase = Files.createDirectory(tempDir.resolve("spill"));
        LsfSpillPolicy policy = LsfSpillPolicy.enabled(spillBase, 64 * 1024, 128 * 1024);
        Duration idle = Duration.ofSeconds(15);
        Set<Long> baselineThreads = livePlatformThreadIds();
        try (P4dMultiStreamServer server = new P4dMultiStreamServer(identity, 0, idle);
             ExecutorService io = newIoExecutor("p4d-relay-io")) {
            QuicMultiStreamSession session = connect(server, server.transport.port(), idle);
            LsfServerStreamGroup group = awaitReadyGroup(server);
            RelayRun relays = new RelayRun(session, group, policy);
            try {
                Frame control = frame(StreamType.CONTROL, 2L, 0x21, "control-before-reset");
                assertEquals(control, relays.exchange(control));
                Frame bulk = frame(StreamType.BULK, 2L, 0x22, "bulk-before-reset");
                assertEquals(bulk, relays.exchange(bulk));

                // Reset only the client's sending half of BULK. The server download reader hits the reset.
                session.stream(StreamType.BULK).resetStream(0x44L);
                assertTrue(relays.serverPump.get(20, TimeUnit.SECONDS),
                        "a single-stream reset must fail the server relay (fail-closed download reader)");
                assertTrue(relays.clientPump.get(20, TimeUnit.SECONDS),
                        "the client relay must fail when the server aborts the QUIC connection in response");
                assertTrue(relays.serverAborted.get());
                assertTrue(relays.clientAborted.get());
                assertFalse(session.isOpen());
                assertTrue(await(Duration.ofSeconds(10), () -> server.distinctCloseEvents() == 1));
                assertTrue(await(Duration.ofSeconds(5), () -> server.groups.isEmpty()));
                assertTrue(group.isClosed());
                assertEquals(LsfStreamManager.State.CLOSED, group.manager().state());
                assertTrue(awaitPeerEof(relays.clientPeer()));
                assertTrue(relays.echoDone.await(10, TimeUnit.SECONDS));
                assertTrue(await(Duration.ofSeconds(10), () -> spillEntries(spillBase) == 0),
                        "spill files must be removed after the stream-reset failure: " + spillEntries(spillBase));
                assertTrue(await(Duration.ofSeconds(10), () -> relayThreads().isEmpty()),
                        "relay threads must terminate after the stream-reset failure: " + relayThreads());
            } finally {
                session.close();
                relays.close();
            }

            try (QuicMultiStreamSession fresh = connect(server, server.transport.port(), idle)) {
                LsfServerStreamGroup freshGroup = awaitReadyGroup(server);
                assertNotSame(group, freshGroup);
                assertTrue(fresh.isOpen());
                Frame probe = frame(StreamType.INTERACTION, 2L, 0x23, "fresh-after-reset");
                fresh.writeFrame(probe);
                assertEquals(probe, readFrame(io, freshGroup.input(StreamType.INTERACTION)));
            }
            assertTrue(await(Duration.ofSeconds(10), () -> server.distinctCloseEvents() == 2));
            assertTrue(await(Duration.ofSeconds(5), () -> server.groups.isEmpty()));
        }
        assertTrue(await(Duration.ofSeconds(15), () -> newKwikThreads(baselineThreads).isEmpty()),
                "no Kwik/relay threads may survive the stream-reset scenario: " + newKwikThreads(baselineThreads));
        assertTrue(workerThreads().isEmpty());
    }

    @Test
    @Timeout(120)
    void localCleanDisconnectDrainsFinishesRelaysWithoutAbortAndLeavesNoSpillOrThreads(@TempDir Path tempDir)
            throws Exception {
        Path spillBase = Files.createDirectory(tempDir.resolve("spill"));
        LsfSpillPolicy policy = LsfSpillPolicy.enabled(spillBase, 64 * 1024, 128 * 1024);
        Duration idle = Duration.ofSeconds(15);
        Set<Long> baselineThreads = livePlatformThreadIds();
        try (P4dMultiStreamServer server = new P4dMultiStreamServer(identity, 0, idle);
             ExecutorService io = newIoExecutor("p4d-relay-io")) {
            QuicMultiStreamSession session = connect(server, server.transport.port(), idle);
            LsfServerStreamGroup group = awaitReadyGroup(server);
            RelayRun relays = new RelayRun(session, group, policy);
            try {
                Frame control = frame(StreamType.CONTROL, 2L, 0x31, "control-before-clean-close");
                assertEquals(control, relays.exchange(control));
                Frame bulk = frame(StreamType.BULK, 2L, 0x32, "bulk-before-clean-close");
                assertEquals(bulk, relays.exchange(bulk));

                // Shape of a player Disconnect / clean Minecraft connection close: the local
                // Minecraft-side TCP peer closes its write direction, the relay drains + FINs all five.
                relays.clientPeer().shutdownOutput();
                assertTrue(relays.echoDone.await(15, TimeUnit.SECONDS),
                        "server relay must propagate client FINs to its local socket within bounded time");
                relays.backendPeer().shutdownOutput();
                assertFalse(relays.clientPump.get(20, TimeUnit.SECONDS),
                        "clean local disconnect must return from the client relay without failure");
                assertFalse(relays.serverPump.get(20, TimeUnit.SECONDS),
                        "the server relay must finish the coordinated five-stream FIN cleanly");
                assertFalse(relays.clientAborted.get(), "clean teardown must not invoke the client relay abort path");
                assertFalse(relays.serverAborted.get(), "clean teardown must not invoke the server relay abort path");
                assertTrue(await(Duration.ofSeconds(10), () -> spillEntries(spillBase) == 0),
                        "spill files must be removed after clean teardown: " + spillEntries(spillBase));
                assertTrue(await(Duration.ofSeconds(10), () -> relayThreads().isEmpty()),
                        "relay threads must terminate after clean teardown: " + relayThreads());
                assertTrue(session.isOpen(), "the QUIC connection itself is only closed by the explicit cleanup");

                session.close();
                assertTrue(await(Duration.ofSeconds(10), () -> server.distinctCloseEvents() == 1));
                assertTrue(await(Duration.ofSeconds(5), () -> server.groups.isEmpty()));
                assertTrue(group.isClosed());
                assertEquals(LsfStreamManager.State.CLOSED, group.manager().state());
                for (LsfStreamContext context : group.manager().contexts()) {
                    assertEquals(LsfStreamContext.State.CLOSED, context.state());
                }
            } finally {
                session.close();
                relays.close();
            }
        }
        assertTrue(await(Duration.ofSeconds(15), () -> newKwikThreads(baselineThreads).isEmpty()),
                "no Kwik/relay threads may survive the clean-disconnect scenario: " + newKwikThreads(baselineThreads));
        assertTrue(workerThreads().isEmpty());
    }

    // ------------------------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------------------------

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

    private static QuicMultiStreamSession connect(P4dMultiStreamServer server, int port, Duration idle)
            throws Exception {
        QuicClientOptions options = QuicClientOptions.builder()
                .alpn(QuicProtocol.ALPN_MULTI_STREAM_V2)
                .connectTimeout(Duration.ofSeconds(3))
                .idleTimeout(idle)
                .build();
        return QuicClientTransport.connectMultiStream("127.0.0.1", port, identity.pin(),
                options, LIMITS, Duration.ofSeconds(10));
    }

    private static LsfServerStreamGroup awaitReadyGroup(P4dMultiStreamServer server) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            for (LsfServerStreamGroup candidate : new ArrayList<>(server.groups.values())) {
                if (candidate.awaitReady(Duration.ofMillis(50))) {
                    return candidate;
                }
            }
            Thread.sleep(25);
        }
        throw new AssertionError("server group did not become READY; groups=" + server.groups.size()
                + " closeEvents=" + server.closeEvents.get());
    }

    private static Frame frame(StreamType type, long sequence, int marker, String text) {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[body.length + 1];
        payload[0] = (byte) marker;
        System.arraycopy(body, 0, payload, 1, body.length);
        return new Frame(FrameType.MINECRAFT_PACKET, 0, type, type.defaultPriority(), sequence, 0L, 0, payload);
    }

    private static Frame readFrame(ExecutorService io, FrameInputStream reader) throws Exception {
        Future<Frame> future = io.submit(reader::readFrame);
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw failure;
        } finally {
            future.cancel(true);
        }
    }

    private static boolean awaitPeerEof(Socket peer) {
        try {
            peer.setSoTimeout(500);
            InputStream in = peer.getInputStream();
            byte[] buffer = new byte[2048];
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (System.nanoTime() < deadline) {
                try {
                    int read = in.read(buffer);
                    if (read < 0) {
                        return true;
                    }
                } catch (SocketTimeoutException waitMore) {
                    // keep waiting
                } catch (IOException closed) {
                    return true;
                }
            }
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    private static int spillEntries(Path base) {
        if (!Files.isDirectory(base)) {
            return 0;
        }
        try (var entries = Files.list(base)) {
            return (int) entries.count();
        } catch (IOException e) {
            return -1;
        }
    }

    private static List<String> relayThreads() {
        List<String> names = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (!thread.isAlive()) {
                continue;
            }
            String name = thread.getName();
            if (name.startsWith("p4d-relay-client") || name.startsWith("p4d-relay-server")
                    || name.startsWith("p4d-backend-echo")) {
                names.add(name);
            }
        }
        return names;
    }

    private static Set<Long> livePlatformThreadIds() {
        Set<Long> ids = new HashSet<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            ids.add(thread.threadId());
        }
        return ids;
    }

    private static List<String> workerThreads() {
        List<String> names = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith(P4dMultiStreamServer.WORKER_PREFIX)) {
                names.add(thread.getName());
            }
        }
        return names;
    }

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
                    || name.startsWith("p4d-")) {
                names.add(name + "#" + thread.threadId());
            }
        }
        return names;
    }

    private record SocketPair(Socket peer, Socket relay) implements AutoCloseable {
        static SocketPair open() throws IOException {
            try (ServerSocket listener = new ServerSocket(0, 1, LOOPBACK_V4)) {
                Socket peer = new Socket("127.0.0.1", listener.getLocalPort());
                Socket relay = listener.accept();
                peer.setTcpNoDelay(true);
                relay.setTcpNoDelay(true);
                return new SocketPair(peer, relay);
            }
        }

        @Override
        public void close() {
            closeQuietly(peer);
            closeQuietly(relay);
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    /** One real relay pair (client + server) owning both local TCP socket pairs and the echo backend. */
    private static final class RelayRun implements AutoCloseable {
        final QuicMultiStreamSession session;
        final LsfServerStreamGroup group;
        final SocketPair clientPair;
        final SocketPair backendPair;
        final ExecutorService callerExecutor;
        final Future<Boolean> clientPump;
        final Future<Boolean> serverPump;
        final AtomicBoolean clientAborted = new AtomicBoolean();
        final AtomicBoolean serverAborted = new AtomicBoolean();
        final CountDownLatch echoDone = new CountDownLatch(1);
        final Thread echoThread;
        final FrameInputStream driverIn;
        final OutputStream driverOut;
        volatile Throwable echoFailure;
        volatile boolean closing;

        RelayRun(QuicMultiStreamSession session, LsfServerStreamGroup group, LsfSpillPolicy policy) throws IOException {
            this.session = session;
            this.group = group;
            this.clientPair = SocketPair.open();
            this.backendPair = SocketPair.open();
            this.clientPair.peer().setSoTimeout(15_000);
            this.driverIn = new FrameInputStream(clientPair.peer().getInputStream(), LIMITS);
            this.driverOut = clientPair.peer().getOutputStream();
            EnumMap<StreamType, FrameInputStream> clientReaders = new EnumMap<>(StreamType.class);
            EnumMap<StreamType, OutputStream> clientOutputs = new EnumMap<>(StreamType.class);
            EnumMap<StreamType, FrameInputStream> serverReaders = new EnumMap<>(StreamType.class);
            EnumMap<StreamType, OutputStream> serverOutputs = new EnumMap<>(StreamType.class);
            for (StreamType type : StreamType.values()) {
                clientReaders.put(type, session.input(type));
                clientOutputs.put(type, session.stream(type).getOutputStream());
                serverReaders.put(type, group.input(type));
                serverOutputs.put(type, group.stream(type).getOutputStream());
            }
            this.callerExecutor = Executors.newFixedThreadPool(2, r -> {
                Thread thread = new Thread(r, "p4d-pump-caller");
                thread.setDaemon(true);
                return thread;
            });
            this.clientPump = callerExecutor.submit(() -> MultiStreamRelay.pump(
                    clientPair.relay(), clientReaders, clientOutputs, LIMITS,
                    () -> {
                        clientAborted.set(true);
                        session.close(0x50L, "client relay test abort");
                    },
                    "p4d-relay-client", policy));
            this.serverPump = callerExecutor.submit(() -> MultiStreamRelay.pump(
                    backendPair.relay(), serverReaders, serverOutputs, LIMITS,
                    () -> {
                        serverAborted.set(true);
                        group.close(0x50L, "server relay test abort");
                    },
                    "p4d-relay-server", policy));
            this.echoThread = Thread.ofPlatform().daemon().name("p4d-backend-echo").unstarted(this::echoLoop);
            this.echoThread.start();
        }

        Socket clientPeer() {
            return clientPair.peer();
        }

        Socket backendPeer() {
            return backendPair.peer();
        }

        /** Writes one Frame into the local Minecraft-like client socket without waiting for its echo. */
        void sendWithoutWaiting(Frame request) throws IOException {
            driverOut.write(FrameCodec.encode(request, LIMITS));
            driverOut.flush();
        }

        /** Writes one Frame through the local Minecraft-like client socket and returns the echoed Frame. */
        Frame exchange(Frame request) throws Exception {
            driverOut.write(FrameCodec.encode(request, LIMITS));
            driverOut.flush();
            Frame echoed = driverIn.readFrame();
            if (echoed == null) {
                throw new IOException("unexpected EOF from the client-side relay");
            }
            return echoed;
        }

        private void echoLoop() {
            try {
                FrameInputStream in = new FrameInputStream(backendPair.peer().getInputStream(), LIMITS);
                OutputStream out = backendPair.peer().getOutputStream();
                Frame frame;
                while ((frame = in.readFrame()) != null) {
                    out.write(FrameCodec.encode(frame, LIMITS));
                    out.flush();
                }
            } catch (IOException e) {
                if (!closing) {
                    echoFailure = e;
                }
            } finally {
                echoDone.countDown();
            }
        }

        @Override
        public void close() {
            closing = true;
            clientPair.close();
            backendPair.close();
            callerExecutor.shutdownNow();
        }
    }
}
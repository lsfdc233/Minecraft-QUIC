package top.lsfstudio.quic.transport;

import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.stream.LsfServerStreamGroup;

import java.net.InetAddress;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared Phase 4D test fixture: a real Kwik UDP server exposing the production multi-stream
 * ALPN, one LsfServerStreamGroup per QuicConnection, and production-like
 * onConnectionClosed cleanup (remove the group from the registry and close it).
 */
final class P4dMultiStreamServer implements AutoCloseable {
    static final String WORKER_PREFIX = "p4d-multistream-worker-";
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;
    private static final InetAddress LOOPBACK_V4 = loopback();
    private static final String LEGACY_ALPN = "p4d-multistream-legacy/1";

    final QuicServerTransport transport;
    final ExecutorService executor;
    final Map<QuicConnection, LsfServerStreamGroup> groups = new ConcurrentHashMap<>();
    final AtomicInteger closeEvents = new AtomicInteger();
    final AtomicInteger createdWorkerThreads = new AtomicInteger();
    /** Distinct connections whose termination callback arrived (Kwik may re-enter the listener once; cleanup is idempotent). */
    final Set<QuicConnection> closedConnections = ConcurrentHashMap.newKeySet();

    int distinctCloseEvents() {
        return closedConnections.size();
    }

    P4dMultiStreamServer(QuicTls.KeyMaterial identity, int port, Duration idleTimeout) throws Exception {
        this.executor = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, WORKER_PREFIX + createdWorkerThreads.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        try {
            this.transport = QuicServerTransport.builder()
                    .port(port)
                    .bindAddress(LOOPBACK_V4)
                    .alpn(LEGACY_ALPN)
                    .keyMaterial(identity)
                    .executor(executor)
                    .streamHandler(stream -> { })
                    .additionalProtocol(QuicProtocol.ALPN_MULTI_STREAM_V2,
                            new QuicServerTransport.ConnectionStreamHandler() {
                                @Override
                                public void accept(QuicConnection connection, QuicStream stream) {
                                    LsfServerStreamGroup group = groups.computeIfAbsent(connection,
                                            c -> new LsfServerStreamGroup(c, LIMITS));
                                    group.acceptStream(stream);
                                }

                                @Override
                                public void onConnectionClosed(QuicConnection connection) {
                                    closeEvents.incrementAndGet();
                                    closedConnections.add(connection);
                                    // Mirror production QuicServerService.handleMultiConnectionClosed: schedule
                                    // the group close on the executor. Because group.close() calls
                                    // connection.close(), Kwik can emit the termination listener once more if
                                    // this cleanup races ahead of its Draining transition; cleanup and the
                                    // production handler are idempotent, so tests count distinct connections.
                                    Runnable cleanup = () -> {
                                        LsfServerStreamGroup group = groups.remove(connection);
                                        if (group != null) {
                                            group.close(0x50L, "QUIC connection closed");
                                        }
                                    };
                                    try {
                                        executor.execute(cleanup);
                                    } catch (RuntimeException rejected) {
                                        cleanup.run();
                                    }
                                }
                            })
                    .maxBidirectionalStreams(8)
                    .maxTotalBidirectionalStreams(8)
                    .handshakeTimeout(Duration.ofSeconds(3))
                    .idleTimeout(idleTimeout)
                    .start();
        } catch (Throwable failure) {
            executor.shutdownNow();
            throw failure;
        }
    }

    @Override
    public void close() {
        try {
            transport.close();
        } finally {
            executor.shutdownNow();
        }
    }

    private static InetAddress loopback() {
        try {
            return InetAddress.getByName("127.0.0.1");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
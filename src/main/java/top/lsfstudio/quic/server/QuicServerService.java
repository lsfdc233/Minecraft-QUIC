package top.lsfstudio.quic.server;

import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import tech.kwik.core.server.ServerConnection;
import top.lsfstudio.quic.QuicConfig;
import top.lsfstudio.quic.bridge.MultiStreamRelay;
import top.lsfstudio.quic.bridge.StreamRelay;
import top.lsfstudio.quic.connection.LsfConnectionContext;
import top.lsfstudio.quic.connection.LsfConnectionContextRegistry;
import top.lsfstudio.quic.connection.TransportMode;
import top.lsfstudio.quic.diagnostics.LsfConnectionMetrics;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsManager;
import top.lsfstudio.quic.diagnostics.LsfQuicStatsSource;
import top.lsfstudio.quic.diagnostics.LsfRole;
import top.lsfstudio.quic.diagnostics.LsfServiceStatus;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfServerStreamGroup;
import top.lsfstudio.quic.transport.QuicServerTransport;
import top.lsfstudio.quic.transport.QuicTls;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns the dedicated-server QUIC listener. Accepted QUIC streams are handed to the
 * ordinary Minecraft TCP listener over loopback, so login, encryption, compression,
 * configuration/play state and all NeoForge payload negotiation stay completely
 * vanilla. The TCP listener is never replaced.
 */
public final class QuicServerService {
    private static final Logger LOGGER = LoggerFactory.getLogger("lsf_quic");
    private static final Object LOCK = new Object();
    private static final int BACKEND_CONNECT_TIMEOUT_MS = 5_000;
    private static final long PROTOCOL_ERROR = 0x51L;
    private static final long RELAY_ERROR = 0x50L;
    private static final int MULTI_STREAM_EFFECTIVE_MIN_CONCURRENT = 8;
    private static final long MULTI_STREAM_EFFECTIVE_MIN_CONNECTION_BUFFER = 8L * 1024L * 1024L;
    private static final long MAX_EFFECTIVE_CONNECTION_BUFFER = 64L * 1024L * 1024L;
    private static final long MULTI_STREAM_EFFECTIVE_MAX_STREAM_BUFFER =
            MAX_EFFECTIVE_CONNECTION_BUFFER / StreamType.values().length;

    /** Kwik enables connection migration only when this JVM property is exactly true (ignoring case). */
    private static final String KWIK_CONNECTION_MIGRATION_PROPERTY =
            "tech.kwik.server.connection-migration.enabled";

    private static final Set<Socket> BACKEND_SOCKETS = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<QuicConnection, LsfServerStreamGroup> MULTI_GROUPS = new ConcurrentHashMap<>();
    private static final Set<LsfServerStreamGroup> MULTI_GROUP_SLOTS = ConcurrentHashMap.newKeySet();
    /** Weak markers for QUIC connections already torn down; late stream callbacks must not create a new group. */
    private static final Set<QuicConnection> CLOSED_MULTI_CONNECTIONS =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final AtomicInteger TUNNEL_IDS = new AtomicInteger();
    private static volatile boolean stopping;
    private static volatile boolean shutdownHookInstalled;

    private static QuicServerTransport transport;
    private static ExecutorService streamExecutor;
    private static Semaphore streamSlots = new Semaphore(0, true);
    private static int backendPort = -1;
    private static InetAddress backendAddress;

    private QuicServerService() {
    }

    /** Effective limits after the Phase 2D five-stream clamp; package-private for tests. */
    record EffectiveMultiStreamConfig(int maxBidirectionalStreams, long streamBufferBytes, long connectionBufferBytes) {
    }

    /**
     * Applies the Phase 2D effective budget without touching config or starting an endpoint.
     * Multi-stream must keep five per-stream receive windows inside the 64 MiB connection budget,
     * so the per-stream buffer is clamped first and the connection buffer is then raised to at
     * least {@code max(8 MiB, 5 * effectiveStreamBuffer)}. Non-multi-stream values are unchanged.
     */
    static EffectiveMultiStreamConfig effectiveMultiStreamConfig(
            boolean multiStream, int maxBidirectionalStreams, long streamBufferBytes, long connectionBufferBytes) {
        if (!multiStream) {
            return new EffectiveMultiStreamConfig(maxBidirectionalStreams, streamBufferBytes, connectionBufferBytes);
        }
        if (maxBidirectionalStreams < MULTI_STREAM_EFFECTIVE_MIN_CONCURRENT) {
            LOGGER.warn("LSF QUIC Phase 2D: server.max_bidirectional_streams={} is below the five-stream requirement; using effective {}",
                    maxBidirectionalStreams, MULTI_STREAM_EFFECTIVE_MIN_CONCURRENT);
            maxBidirectionalStreams = MULTI_STREAM_EFFECTIVE_MIN_CONCURRENT;
        }
        if (streamBufferBytes > MULTI_STREAM_EFFECTIVE_MAX_STREAM_BUFFER) {
            LOGGER.warn("LSF QUIC Phase 2D: server.stream_buffer_bytes={} cannot fit five streams in the 64 MiB connection budget; using effective {}",
                    streamBufferBytes, MULTI_STREAM_EFFECTIVE_MAX_STREAM_BUFFER);
            streamBufferBytes = MULTI_STREAM_EFFECTIVE_MAX_STREAM_BUFFER;
        }
        long requiredBuffer = Math.max(MULTI_STREAM_EFFECTIVE_MIN_CONNECTION_BUFFER,
                streamBufferBytes * StreamType.values().length);
        if (connectionBufferBytes < requiredBuffer) {
            LOGGER.warn("LSF QUIC Phase 2D: server.connection_buffer_bytes={} is below the five-stream safe budget; using effective {}",
                    connectionBufferBytes, requiredBuffer);
            connectionBufferBytes = requiredBuffer;
        }
        return new EffectiveMultiStreamConfig(maxBidirectionalStreams, streamBufferBytes, connectionBufferBytes);
    }

    /**
     * Returns the initial UDP source endpoint that Kwik observed on the datagram which created this
     * server connection. Only {@link ServerConnection} exposes it; a plain {@link QuicConnection}
     * or a missing/unresolved endpoint fails closed. The value is never read from Minecraft payload
     * fields.
     *
     * <p>This is an observed transport endpoint, not an authenticated account identity or an
     * unforgeable identity. Kwik accepts early data by default ({@code acceptEarlyData=true}) and
     * can start the application protocol for 0-RTT before the handshake is fully confirmed; do not
     * use this value as proof of identity.</p>
     *
     * <p>Kwik's initial remote address is only the current path endpoint while connection migration
     * is disabled (the default and the only supported LSF mode). If the Kwik migration property is
     * enabled, fail closed instead of projecting an address that can become stale after a path
     * change.</p>
     */
    static InetSocketAddress initialRemoteAddress(QuicConnection connection) {
        if (Boolean.parseBoolean(System.getProperty(KWIK_CONNECTION_MIGRATION_PROPERTY, "false"))) {
            throw new IllegalStateException(
                    "Kwik connection migration is enabled; the initial remote address is not the current peer");
        }
        if (!(connection instanceof ServerConnection serverConnection)) {
            throw new IllegalStateException(
                    "QUIC connection does not expose a server-observed remote endpoint");
        }
        InetSocketAddress remote = serverConnection.getInitialRemoteAddress();
        if (remote == null || remote.getAddress() == null) {
            throw new IllegalStateException(
                    "QUIC ServerConnection has no resolved initial remote endpoint");
        }
        return remote;
    }

    public static void onServerStarting(ServerStartingEvent event) {
        start(event.getServer());
    }

    public static void onServerStopping(ServerStoppingEvent event) {
        stop("server stopping");
    }

    public static void onServerStopped(ServerStoppedEvent event) {
        // Youer may halt during stopServer(), so ServerStoppingEvent is the primary cleanup.
        stop("server stopped");
    }

    /** Starts the optional QUIC listener. Never throws into the server lifecycle. */
    public static void start(MinecraftServer server) {
        synchronized (LOCK) {
            if (transport != null) {
                return;
            }
            try {
                if (!QuicConfig.SERVER_ENABLED.get()) {
                    LOGGER.info("LSF QUIC server is disabled by config; vanilla TCP remains available");
                    return;
                }
                if (!server.isDedicatedServer() && !QuicConfig.SERVER_INTEGRATED_ENABLED.get()) {
                    LOGGER.debug("LSF QUIC: skipping integrated server (integrated_enabled=false)");
                    return;
                }
                int port = server.getPort();
                if (port <= 0 || port > 65535) {
                    LOGGER.warn("LSF QUIC: server.getPort() returned {} (server-port=0 is not supported); QUIC disabled, TCP unaffected", port);
                    return;
                }

                Path certificatePath = QuicConfig.certificatePath();
                Path privateKeyPath = QuicConfig.privateKeyPath();
                QuicTls.KeyMaterial material = loadOrCreateIdentity(certificatePath, privateKeyPath);
                if (material == null) {
                    return;
                }
                String fingerprint = material.sha256Hex();
                LOGGER.info("LSF QUIC server certificate SHA-256: {}", fingerprint);
                LOGGER.info("Add a client pin line: <server-host>:{}={} (in config/lsf_quic-common.toml, [client] trusted_server_pins)", port, fingerprint);

                backendPort = port;
                backendAddress = InetAddress.getByName(QuicConfig.SERVER_BACKEND_ADDRESS.get());
                streamSlots = new Semaphore(QuicConfig.SERVER_MAX_CONNECTIONS.get(), true);
                streamExecutor = Executors.newThreadPerTaskExecutor(
                        Thread.ofVirtual().name("lsf-quic-server-stream-", 0).factory());
                stopping = false;

                InetAddress bindAddress = InetAddress.getByName(QuicConfig.SERVER_BIND_ADDRESS.get());
                boolean packetAware = QuicConfig.SERVER_PACKET_AWARE.get();
                boolean multiStream = packetAware && QuicConfig.SERVER_MULTI_STREAM.get();
                EffectiveMultiStreamConfig effective = effectiveMultiStreamConfig(
                        multiStream,
                        QuicConfig.SERVER_MAX_BIDIRECTIONAL_STREAMS.get(),
                        QuicConfig.SERVER_STREAM_BUFFER_BYTES.get(),
                        QuicConfig.SERVER_CONNECTION_BUFFER_BYTES.get());
                int maxBidirectionalStreams = effective.maxBidirectionalStreams();
                long streamBufferBytes = effective.streamBufferBytes();
                long connectionBufferBytes = effective.connectionBufferBytes();
                QuicServerTransport.Builder endpointBuilder = QuicServerTransport.builder()
                        .port(port)
                        .bindAddress(bindAddress)
                        .alpn(QuicProtocol.ALPN)
                        .keyMaterial(material)
                        .executor(streamExecutor)
                        .streamHandler(QuicServerService::handleStream)
                        .maxBidirectionalStreams(maxBidirectionalStreams)
                        .maxTotalBidirectionalStreams(maxBidirectionalStreams)
                        .maxBidirectionalStreamBufferSize(streamBufferBytes)
                        .maxConnectionBufferSize(connectionBufferBytes)
                        .handshakeTimeout(Duration.ofMillis(QuicConfig.SERVER_HANDSHAKE_TIMEOUT_MS.get()))
                        .idleTimeout(Duration.ofMillis(QuicConfig.SERVER_IDLE_TIMEOUT_MS.get()));
                if (packetAware) {
                    endpointBuilder.additionalProtocol(QuicProtocol.ALPN_PACKET_V2,
                            new QuicServerTransport.ConnectionStreamHandler() {
                                @Override
                                public void accept(QuicConnection connection, QuicStream stream) {
                                    handlePacketAwareStream(connection, stream);
                                }
                            });
                }
                if (multiStream) {
                    endpointBuilder.additionalProtocol(QuicProtocol.ALPN_MULTI_STREAM_V2,
                            new QuicServerTransport.ConnectionStreamHandler() {
                                @Override
                                public void accept(QuicConnection connection, QuicStream stream) {
                                    handleMultiStream(connection, stream);
                                }

                                @Override
                                public void onConnectionClosed(QuicConnection connection) {
                                    handleMultiConnectionClosed(connection);
                                }
                            });
                    LOGGER.info("LSF QUIC Phase 2D multi-stream enabled: alpn={}, effective max_bidirectional_streams={}, connection_buffer_bytes={}",
                            QuicProtocol.ALPN_MULTI_STREAM_V2, maxBidirectionalStreams, connectionBufferBytes);
                }
                QuicServerTransport candidate = endpointBuilder.start();
                transport = candidate;
                installShutdownHook();
                LsfDiagnosticsManager.setServiceStatus(new LsfServiceStatus(
                        true, candidate.port(), bindAddress.getHostAddress(), packetAware, multiStream,
                        System.currentTimeMillis()));
                LOGGER.info("LSF QUIC listening on udp://{} (alpn={}, packet_aware={}, multi_stream={}); TCP listener untouched, clients without the mod keep using TCP",
                        candidate.localAddress(), candidate.alpn(), packetAware, multiStream);
            } catch (Throwable t) {
                LOGGER.error("LSF QUIC failed to start; the server keeps running with vanilla TCP only", t);
                cleanupResources();
            }
        }
    }

    private static QuicTls.KeyMaterial loadOrCreateIdentity(Path certificatePath, Path privateKeyPath) throws Exception {
        boolean hasCertificate = Files.exists(certificatePath);
        boolean hasPrivateKey = Files.exists(privateKeyPath);
        if (hasCertificate != hasPrivateKey) {
            LOGGER.error("LSF QUIC: only one of certificate/key exists ({} vs {}); fix or remove both. QUIC disabled, TCP unaffected",
                    certificatePath, privateKeyPath);
            return null;
        }
        if (hasCertificate) {
            return QuicTls.loadPem(certificatePath, privateKeyPath);
        }
        if (!QuicConfig.SERVER_AUTO_GENERATE_CERTIFICATE.get()) {
            LOGGER.error("LSF QUIC: certificate files are missing and auto_generate_certificate=false; QUIC disabled, TCP unaffected");
            return null;
        }
        if (certificatePath.getParent() != null) {
            Files.createDirectories(certificatePath.getParent());
        }
        if (privateKeyPath.getParent() != null) {
            Files.createDirectories(privateKeyPath.getParent());
        }
        QuicTls.KeyMaterial material = QuicTls.generateSelfSigned(
                "LSF QUIC Server", Duration.ofDays(3650), List.of("localhost", "127.0.0.1"));
        QuicTls.savePem(certificatePath, privateKeyPath, material);
        LOGGER.info("LSF QUIC generated self-signed certificate at {} (key: {}). Publish only its SHA-256 pin to clients",
                certificatePath, privateKeyPath);
        return material;
    }

    private static void installShutdownHook() {
        if (!shutdownHookInstalled) {
            shutdownHookInstalled = true;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> stop("JVM shutdown"), "lsf-quic-shutdown"));
        }
    }

    public static void stop(String reason) {
        synchronized (LOCK) {
            stopping = true;
            if (transport == null && streamExecutor == null) {
                return;
            }
            LOGGER.info("LSF QUIC stopping endpoint ({})", reason);
            cleanupResources();
        }
    }

    private static void cleanupResources() {
        LsfDiagnosticsManager.setServiceStatus(LsfServiceStatus.stopped());
        QuicServerTransport current = transport;
        transport = null;
        if (current != null) {
            try {
                current.close();
            } catch (Throwable t) {
                LOGGER.warn("LSF QUIC: error while closing endpoint", t);
            }
        }
        for (LsfServerStreamGroup group : MULTI_GROUPS.values()) {
            try {
                group.close();
            } catch (Throwable ignored) {
            }
        }
        MULTI_GROUPS.clear();
        MULTI_GROUP_SLOTS.clear();
        CLOSED_MULTI_CONNECTIONS.clear();
        for (Socket socket : BACKEND_SOCKETS) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        BACKEND_SOCKETS.clear();
        LsfConnectionContextRegistry.clearServerHandoffs();
        ExecutorService executor = streamExecutor;
        streamExecutor = null;
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /**
     * Phase 1 raw tunnel. Its callback receives only a QuicStream and Kwik 0.12.5 exposes no
     * owner/connection getter on that interface, so this path cannot obtain a trustworthy remote
     * endpoint. Do not approximate it from the loopback TCP socket or client payload; only the
     * packet-aware /2 and /3 server contexts carry the observed initial UDP endpoint
     * ({@link #initialRemoteAddress}).
     */
    private static void handleStream(QuicStream stream) {
        if (stopping || streamExecutor == null) {
            abortStream(stream);
            return;
        }
        if (!streamSlots.tryAcquire()) {
            LOGGER.warn("LSF QUIC: connection limit reached; rejecting a stream");
            abortStream(stream);
            return;
        }
        int id = TUNNEL_IDS.incrementAndGet();
        Socket backend = null;
        try {
            backend = new Socket();
            backend.setTcpNoDelay(true);
            backend.connect(new InetSocketAddress(backendAddress, backendPort), BACKEND_CONNECT_TIMEOUT_MS);
            BACKEND_SOCKETS.add(backend);
            LOGGER.debug("LSF QUIC stream {} accepted; handing to local Minecraft TCP listener", id);
            boolean failed = StreamRelay.pump(
                    backend,
                    stream.getInputStream(),
                    stream.getOutputStream(),
                    () -> {
                        try {
                            stream.getOutputStream().close();
                        } catch (IOException ignored) {
                        }
                    },
                    () -> abortStream(stream),
                    "lsf-quic-server-" + id
            );
            if (failed) {
                LOGGER.debug("LSF QUIC stream {} ended after a relay error", id);
            }
        } catch (Throwable t) {
            if (!stopping) {
                LOGGER.warn("LSF QUIC stream {} could not be bridged to the local Minecraft listener: {}", id, t.toString());
            }
            abortStream(stream);
        } finally {
            if (backend != null) {
                BACKEND_SOCKETS.remove(backend);
                try {
                    backend.close();
                } catch (IOException ignored) {
                }
            }
            streamSlots.release();
        }
    }

    /**
     * Phase 2C: the lsf-quic/2 stream carries LSF Frame v2 bytes, not a raw Minecraft
     * TCP stream. The local Minecraft pipeline gets the same bytes over a loopback
     * socket whose source port identifies the per-connection context. The normal
     * Minecraft login still runs; only its wire bytes are wrapped in LSF frames.
     */
    private static void handlePacketAwareStream(QuicConnection connection, QuicStream stream) {
        if (stopping || streamExecutor == null) {
            abortStream(stream);
            return;
        }
        if (!streamSlots.tryAcquire()) {
            LOGGER.warn("LSF QUIC: connection limit reached; rejecting a packet-aware stream");
            abortStream(stream);
            return;
        }
        int id = TUNNEL_IDS.incrementAndGet();
        Socket backend = null;
        int sourcePort = -1;
        InetSocketAddress sourceEndpoint = null;
        LsfConnectionContext context = null;
        try {
            // Capture the Kwik-observed initial UDP endpoint before the context becomes visible to the
            // loopback handoff. Missing endpoint support fails closed through the catch below.
            InetSocketAddress remoteAddress = initialRemoteAddress(connection);
            context = LsfConnectionContext.negotiating(
                    TransportMode.QUIC_PACKET_V2,
                    backendAddress.getHostAddress(),
                    backendPort,
                    ProtocolLimits.PACKET_TRANSPORT,
                    () -> abortStream(stream),
                    remoteAddress);
            LsfConnectionMetrics diagnostics = LsfDiagnosticsManager.attachContext(context, LsfRole.SERVER);
            diagnostics.attachQuicStats(LsfQuicStatsSource.of(connection));
            context.markActive();
            backend = new Socket();
            backend.setTcpNoDelay(true);
            backend.bind(new InetSocketAddress(backendAddress, 0));
            sourcePort = backend.getLocalPort();
            sourceEndpoint = (InetSocketAddress) backend.getLocalSocketAddress();
            // Must be visible before connect(): channelActive for the server Connection can
            // run as soon as the kernel completes the loopback handshake.
            LsfConnectionContextRegistry.registerServerBackend(sourceEndpoint, context);
            backend.connect(new InetSocketAddress(backendAddress, backendPort), BACKEND_CONNECT_TIMEOUT_MS);
            BACKEND_SOCKETS.add(backend);
            LOGGER.debug("LSF QUIC packet-aware stream {} accepted (context {}, source port {})", id, context.id(), sourcePort);
            boolean failed = StreamRelay.pump(
                    backend,
                    stream.getInputStream(),
                    stream.getOutputStream(),
                    () -> {
                        try {
                            stream.getOutputStream().close();
                        } catch (IOException ignored) {
                        }
                    },
                    () -> abortStream(stream),
                    "lsf-quic-packet-server-" + id
            );
            if (failed) {
                LsfDiagnosticsManager.recordFailure(LsfRole.SERVER, "packet-relay", "RELAY_ERROR");
                LOGGER.debug("LSF QUIC packet-aware stream {} ended after a relay error", id);
            }
        } catch (Throwable t) {
            if (!stopping) {
                LsfDiagnosticsManager.recordFailure(LsfRole.SERVER, "packet-bridge", LsfDiagnosticsManager.failureLabel(t));
                LOGGER.warn("LSF QUIC packet-aware stream {} could not be bridged to the local Minecraft listener: {}", id, t.toString());
            }
            abortStream(stream);
        } finally {
            if (sourceEndpoint != null) {
                // No-op if channelActive already consumed it. Otherwise this prevents a stale
                // hand-off from binding to a future, unrelated loopback connection.
                LsfConnectionContextRegistry.takeServerBackend(sourceEndpoint);
            }
            if (context != null) {
                context.close();
            }
            if (backend != null) {
                BACKEND_SOCKETS.remove(backend);
                try {
                    backend.close();
                } catch (IOException ignored) {
                }
            }
            streamSlots.release();
        }
    }
    /** Phase 2D: connection-aware entry; one group and one backend per QUIC connection. */
    private static void handleMultiStream(QuicConnection connection, QuicStream stream) {
        if (stopping || streamExecutor == null || CLOSED_MULTI_CONNECTIONS.contains(connection)) {
            abortStream(stream);
            return;
        }
        LsfServerStreamGroup group;
        try {
            group = MULTI_GROUPS.computeIfAbsent(connection, c -> {
                if (CLOSED_MULTI_CONNECTIONS.contains(c)) {
                    return null;
                }
                if (!streamSlots.tryAcquire()) {
                    LOGGER.warn("LSF QUIC multi-stream connection limit reached; rejecting a stream");
                    return null;
                }
                LsfServerStreamGroup candidate = new LsfServerStreamGroup(c, ProtocolLimits.PACKET_TRANSPORT);
                MULTI_GROUP_SLOTS.add(candidate);
                candidate.readyFuture().whenComplete((ignored, error) -> {
                    if (error == null) {
                        try {
                            streamExecutor.execute(() -> startMultiSession(candidate));
                        } catch (RuntimeException rejected) {
                            candidate.close(RELAY_ERROR, "multi-stream executor rejected session");
                        }
                    } else {
                        LsfDiagnosticsManager.recordFailure(LsfRole.SERVER, "multi-group",
                                LsfDiagnosticsManager.failureLabel(error));
                        cleanupMultiGroup(c, candidate);
                    }
                });
                return candidate;
            });
        } catch (RuntimeException e) {
            LOGGER.warn("LSF QUIC multi-stream group setup failed: {}", e.toString());
            abortStream(stream);
            return;
        }
        if (group == null) {
            abortStream(stream);
            return;
        }
        // Re-check after computeIfAbsent: the disconnected listener can run while a new group is
        // not yet visible in MULTI_GROUPS, miss it, and return. Without this second check the
        // just-inserted group would never be closed and its streamSlots permit would leak.
        if (CLOSED_MULTI_CONNECTIONS.contains(connection)) {
            group.close(RELAY_ERROR, "QUIC connection closed before group setup completed");
            cleanupMultiGroup(connection, group);
            abortStream(stream);
            return;
        }
        group.acceptStream(stream);
    }

    /**
     * Kwik's per-connection callback thread: only look up and schedule cleanup. If a QUIC
     * connection dies before all five StreamInit requests arrive, no readyFuture completion
     * would otherwise release this group's map entry and streamSlots permit.
     */
    private static void handleMultiConnectionClosed(QuicConnection connection) {
        CLOSED_MULTI_CONNECTIONS.add(connection);
        LsfServerStreamGroup group = MULTI_GROUPS.get(connection);
        if (group == null) {
            return;
        }
        Runnable cleanup = () -> {
            group.close(RELAY_ERROR, "QUIC connection closed");
            cleanupMultiGroup(connection, group);
        };
        ExecutorService executor = streamExecutor;
        if (executor != null) {
            try {
                executor.execute(cleanup);
                return;
            } catch (RuntimeException rejected) {
                // fall through to inline best-effort cleanup
            }
        }
        cleanup.run();
    }

    private static void cleanupMultiGroup(QuicConnection connection, LsfServerStreamGroup group) {
        MULTI_GROUPS.remove(connection, group);
        if (MULTI_GROUP_SLOTS.remove(group)) {
            streamSlots.release();
        }
    }

    /** Starts the single loopback backend and frame-aware five-stream pump for a ready group. */
    private static void startMultiSession(LsfServerStreamGroup group) {
        if (stopping) {
            group.close(RELAY_ERROR, "server stopping");
            cleanupMultiGroup(group.connection(), group);
            return;
        }
        int id = TUNNEL_IDS.incrementAndGet();
        Socket backend = null;
        InetSocketAddress sourceEndpoint = null;
        LsfConnectionContext context = null;
        try {
            // One QUIC connection owns one backend and one context; all five logical streams
            // therefore share the single observed initial UDP endpoint from group.connection().
            InetSocketAddress remoteAddress = initialRemoteAddress(group.connection());
            context = LsfConnectionContext.negotiatingMultiStream(
                    backendAddress.getHostAddress(), backendPort, ProtocolLimits.PACKET_TRANSPORT,
                    group.router(), group::close, remoteAddress);
            LsfConnectionMetrics diagnostics = LsfDiagnosticsManager.attachContext(context, LsfRole.SERVER);
            diagnostics.attachQuicStats(LsfQuicStatsSource.of(group.connection()));
            context.markActive();
            backend = new Socket();
            backend.setTcpNoDelay(true);
            backend.bind(new InetSocketAddress(backendAddress, 0));
            sourceEndpoint = (InetSocketAddress) backend.getLocalSocketAddress();
            LsfConnectionContextRegistry.registerServerBackend(sourceEndpoint, context);
            backend.connect(new InetSocketAddress(backendAddress, backendPort), BACKEND_CONNECT_TIMEOUT_MS);
            BACKEND_SOCKETS.add(backend);
            LOGGER.info("LSF QUIC multi-stream group {} accepted (context {}, source port {}); streams={}",
                    id, context.id(), sourceEndpoint.getPort(), group.streams().size());
            EnumMap<StreamType, OutputStream> outputs = new EnumMap<>(StreamType.class);
            for (StreamType type : StreamType.values()) {
                QuicStream quicStream = group.stream(type);
                if (quicStream == null) {
                    throw new IOException("Multi-stream group is missing logical stream " + type);
                }
                outputs.put(type, quicStream.getOutputStream());
            }
            boolean failed = MultiStreamRelay.pump(
                    backend,
                    group.inputs(),
                    outputs,
                    ProtocolLimits.PACKET_TRANSPORT,
                    () -> group.close(RELAY_ERROR, "server multi-stream relay failed"),
                    "lsf-quic-multi-server-" + id,
                    QuicConfig.multiStreamSpillPolicy(),
                    diagnostics
            );
            if (failed) {
                LsfDiagnosticsManager.recordFailure(LsfRole.SERVER, "multi-relay", "RELAY_ERROR");
            }
            LOGGER.info("LSF QUIC multi-stream group {} ended ({}); frames: {}", id, failed ? "relay error" : "closed", group.manager().summary());
        } catch (Throwable t) {
            if (!stopping) {
                LsfDiagnosticsManager.recordFailure(LsfRole.SERVER, "multi-bridge", LsfDiagnosticsManager.failureLabel(t));
                LOGGER.warn("LSF QUIC multi-stream group {} could not be bridged to the local Minecraft listener: {}",
                        id, t.toString());
            }
            group.close(RELAY_ERROR, "multi-stream server bridge failed");
        } finally {
            if (sourceEndpoint != null) {
                LsfConnectionContextRegistry.takeServerBackend(sourceEndpoint);
            }
            if (context != null) {
                context.close();
            } else {
                group.close();
            }
            cleanupMultiGroup(group.connection(), group);
            if (backend != null) {
                BACKEND_SOCKETS.remove(backend);
                try {
                    backend.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void abortStream(QuicStream stream) {
        try {
            stream.abortReading(PROTOCOL_ERROR);
        } catch (Throwable ignored) {
        }
        try {
            stream.resetStream(PROTOCOL_ERROR);
        } catch (Throwable ignored) {
        }
    }

    /** For diagnostics/tests. */
    public static boolean isRunning() {
        QuicServerTransport current = transport;
        return current != null && !current.isClosed();
    }
}

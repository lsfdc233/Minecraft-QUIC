package top.lsfstudio.quic.server;

import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.kwik.core.QuicStream;
import top.lsfstudio.quic.QuicConfig;
import top.lsfstudio.quic.bridge.StreamRelay;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.transport.QuicServerTransport;
import top.lsfstudio.quic.transport.QuicTls;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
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

    private static final Set<Socket> BACKEND_SOCKETS = ConcurrentHashMap.newKeySet();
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
                QuicServerTransport candidate = QuicServerTransport.builder()
                        .port(port)
                        .bindAddress(bindAddress)
                        .alpn(QuicProtocol.ALPN)
                        .keyMaterial(material)
                        .executor(streamExecutor)
                        .streamHandler(QuicServerService::handleStream)
                        .maxBidirectionalStreams(QuicConfig.SERVER_MAX_BIDIRECTIONAL_STREAMS.get())
                        .maxTotalBidirectionalStreams(QuicConfig.SERVER_MAX_BIDIRECTIONAL_STREAMS.get())
                        .maxBidirectionalStreamBufferSize(QuicConfig.SERVER_STREAM_BUFFER_BYTES.get())
                        .maxConnectionBufferSize(QuicConfig.SERVER_CONNECTION_BUFFER_BYTES.get())
                        .handshakeTimeout(Duration.ofMillis(QuicConfig.SERVER_HANDSHAKE_TIMEOUT_MS.get()))
                        .idleTimeout(Duration.ofMillis(QuicConfig.SERVER_IDLE_TIMEOUT_MS.get()))
                        .start();
                transport = candidate;
                installShutdownHook();
                LOGGER.info("LSF QUIC listening on udp://{} (alpn={}); TCP listener untouched, clients without the mod keep using TCP",
                        candidate.localAddress(), candidate.alpn());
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
        QuicServerTransport current = transport;
        transport = null;
        if (current != null) {
            try {
                current.close();
            } catch (Throwable t) {
                LOGGER.warn("LSF QUIC: error while closing endpoint", t);
            }
        }
        for (Socket socket : BACKEND_SOCKETS) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        BACKEND_SOCKETS.clear();
        ExecutorService executor = streamExecutor;
        streamExecutor = null;
        if (executor != null) {
            executor.shutdownNow();
        }
    }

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
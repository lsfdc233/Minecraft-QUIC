package top.lsfstudio.quic.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.lsfstudio.quic.QuicConfig;
import top.lsfstudio.quic.bridge.MultiStreamRelay;
import top.lsfstudio.quic.bridge.StreamRelay;
import top.lsfstudio.quic.connection.LsfConnectionContextRegistry;
import top.lsfstudio.quic.connection.QuicConnectionNegotiator;
import top.lsfstudio.quic.diagnostics.LsfConnectionMetrics;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsManager;
import top.lsfstudio.quic.diagnostics.LsfFallbackReason;
import top.lsfstudio.quic.diagnostics.LsfRole;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;
import top.lsfstudio.quic.transport.PinRotationPolicy;
import top.lsfstudio.quic.transport.QuicClientOptions;
import top.lsfstudio.quic.transport.QuicClientSession;
import top.lsfstudio.quic.transport.QuicClientTransport;
import top.lsfstudio.quic.transport.QuicMultiStreamSession;
import top.lsfstudio.quic.transport.QuicSecurityException;
import top.lsfstudio.quic.transport.QuicTransportException;
import top.lsfstudio.quic.transport.ServerPinResolver;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Client-side TCP-to-QUIC bridge used by the two narrow Mixin hooks.
 *
 * <p>The hooks only remember the address selected in ConnectScreen and replace the
 * physical endpoint passed to Connection.connect.  Minecraft itself still opens a
 * plain TCP socket, but it connects to a loopback listener owned by this class.  That
 * listener either opens a pinned raw-QUIC session to the real server or, for a
 * non-security failure, opens a normal TCP fallback connection.  The Minecraft
 * pipeline, packet format, login encryption, compression and NeoForge payload
 * negotiation are therefore never touched.</p>
 */
public final class QuicClientBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("lsf_quic");
    private static final String CONNECTOR_THREAD_PREFIX = "Server Connector #";
    private static final int LOOPBACK_ACCEPT_TIMEOUT_MS = 30_000;
    private static final int FALLBACK_TCP_CONNECT_TIMEOUT_MS = 5_000;
    private static final long RELAY_ERROR = 0x50L;

    private static final AtomicReference<PendingTarget> PENDING = new AtomicReference<>();
    private static final AtomicLong TUNNEL_SEQUENCE = new AtomicLong();

    private record PendingTarget(String host, int port) {
    }

    /** Pre-dial action derived purely from the local pin config and client.fallback_tcp. */
    enum PinAction {
        /** A usable current pin policy exists: dial QUIC with the full rotation policy. */
        DIAL_PINNED_QUIC,
        /** No pin entry targets this endpoint and fallback_tcp=true: legacy plain TCP path. */
        USE_PLAIN_TCP_UNCONFIGURED,
        /** No pin entry targets this endpoint and fallback_tcp=false: legacy refusal. */
        REFUSE_UNCONFIGURED_NO_FALLBACK,
        /** This endpoint has pin config but no usable current pin: refuse, never plain TCP. */
        REFUSE_MISCONFIGURED
    }

    /** Pure bridge pin decision plus the policy/warnings needed for logging. */
    record PinSelection(PinAction action, PinRotationPolicy policy, List<String> warnings, String problem) {
        PinSelection {
            java.util.Objects.requireNonNull(action, "action");
            warnings = List.copyOf(java.util.Objects.requireNonNull(warnings, "warnings"));
        }
    }

    /**
     * Pure, NeoForge-independent bridge decision (package-private for tests). A fully
     * unconfigured endpoint keeps the legacy plain-TCP path only when fallback_tcp=true.
     * An endpoint that has pin configuration intent but no usable current pin is
     * {@link PinAction#REFUSE_MISCONFIGURED} irrespective of fallback_tcp: it must never
     * silently downgrade to plaintext TCP.
     */
    static PinSelection selectPin(List<? extends String> entries, String host, int port, boolean fallbackTcp) {
        ServerPinResolver.Resolution resolved = ServerPinResolver.resolveForEndpoint(entries, host, port);
        PinAction action = switch (resolved.status()) {
            case CONFIGURED -> PinAction.DIAL_PINNED_QUIC;
            case UNCONFIGURED -> fallbackTcp
                    ? PinAction.USE_PLAIN_TCP_UNCONFIGURED
                    : PinAction.REFUSE_UNCONFIGURED_NO_FALLBACK;
            case MISCONFIGURED -> PinAction.REFUSE_MISCONFIGURED;
        };
        return new PinSelection(action, resolved.policy(), resolved.warnings(), resolved.problem());
    }

    private QuicClientBridge() {
    }

    /** Called on the UI/connection-request thread before vanilla resolves the address. */
    public static void rememberRequestedServer(String host, int port) {
        if (host == null || host.isBlank() || port < 1 || port > 65535) {
            PENDING.set(null);
            return;
        }
        PENDING.set(new PendingTarget(host.trim(), port));
    }

    /** Called from Connection.connect on the "Server Connector #N" thread. */
    public static InetSocketAddress redirectResolvedAddress(InetSocketAddress resolved) {
        if (resolved == null) {
            return null;
        }
        if (!Thread.currentThread().getName().startsWith(CONNECTOR_THREAD_PREFIX)) {
            // Never touch status pings, Realms or any other caller of Connection.connect.
            return resolved;
        }
        PendingTarget target = PENDING.getAndSet(null);
        if (target == null) {
            return resolved;
        }
        try {
            if (!QuicConfig.CLIENT_ENABLED.get() || !QuicConfig.CLIENT_PREFER_QUIC.get()) {
                return resolved;
            }
            boolean fallbackTcp = QuicConfig.CLIENT_FALLBACK_TCP.get();
            PinSelection selection;
            try {
                selection = findPinPolicy(target.host(), target.port(), fallbackTcp);
            } catch (RuntimeException e) {
                // Once local pin configuration is being evaluated, an unexpected resolver failure
                // must fail closed instead of reaching the generic catch below that may use TCP.
                LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "pin-config", LsfDiagnosticsManager.failureLabel(e));
                LOGGER.error("LSF QUIC: could not evaluate certificate pin configuration for {}:{}; refusing to connect and refusing plaintext TCP fallback: {}",
                        target.host(), target.port(), e.toString());
                throw new IllegalStateException("LSF QUIC: could not evaluate certificate pin configuration for "
                        + target.host() + ":" + target.port() + " (refusing TCP fallback)", e);
            }
            for (String warning : selection.warnings()) {
                LOGGER.warn("LSF QUIC: {}", warning);
            }
            if (selection.action() == PinAction.REFUSE_MISCONFIGURED) {
                // Phase 5 diagnostics: the misconfiguration is a client failure, never a TCP fallback.
                LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "pin-config", "MISCONFIGURED");
                LOGGER.error("LSF QUIC: certificate pin configuration for {}:{} is invalid ({}); refusing to connect and refusing plaintext TCP fallback",
                        target.host(), target.port(), selection.problem());
                throw new IllegalStateException("LSF QUIC: certificate pin configuration for " + target.host() + ":" + target.port()
                        + " has no usable current pin; fix client.trusted_server_pins (refusing TCP fallback)");
            }
            if (selection.action() == PinAction.USE_PLAIN_TCP_UNCONFIGURED) {
                // Phase 5 diagnostics: only a genuinely unconfigured endpoint records NO_PIN fallback.
                LsfDiagnosticsManager.recordFallback(LsfFallbackReason.NO_PIN);
                LOGGER.info("LSF QUIC: no certificate pin configured for {}:{}; using normal TCP", target.host(), target.port());
                return resolved;
            }
            if (selection.action() == PinAction.REFUSE_UNCONFIGURED_NO_FALLBACK) {
                throw new IllegalStateException("LSF QUIC: no certificate pin for " + target.host() + ":" + target.port() + " and client.fallback_tcp=false");
            }
            PinRotationPolicy pin = selection.policy();
            if (resolved.getAddress() == null) {
                if (fallbackTcp) {
                    LsfDiagnosticsManager.recordFallback(LsfFallbackReason.UNRESOLVED_ENDPOINT);
                    LOGGER.warn("LSF QUIC: unresolved endpoint {}; using normal TCP", resolved);
                    return resolved;
                }
                throw new IllegalStateException("LSF QUIC: unresolved endpoint " + resolved + " and client.fallback_tcp=false");
            }
            InetSocketAddress dialTarget = new InetSocketAddress(resolved.getAddress(), resolved.getPort());
            if (QuicConfig.CLIENT_PACKET_AWARE.get()) {
                InetSocketAddress packetAware = null;
                if (QuicConfig.CLIENT_MULTI_STREAM.get()) {
                    packetAware = tryMultiStreamPreflight(target, dialTarget, pin);
                    if (packetAware == null) {
                        LOGGER.info("LSF QUIC Phase 2D multi-stream unavailable for {}:{}; trying Phase 2C single-stream preflight",
                                target.host(), target.port());
                    }
                }
                if (packetAware == null) {
                    packetAware = tryPacketAwarePreflight(target, dialTarget, pin);
                }
                if (packetAware != null) {
                    return packetAware;
                }
            }
            ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            listener.setSoTimeout(LOOPBACK_ACCEPT_TIMEOUT_MS);
            long id = TUNNEL_SEQUENCE.incrementAndGet();
            InetSocketAddress loopback = new InetSocketAddress(listener.getInetAddress(), listener.getLocalPort());
            Thread.ofPlatform()
                    .daemon()
                    .name("lsf-quic-tunnel-" + id)
                    .start(() -> serve(listener, target, dialTarget, pin, fallbackTcp, id));
            LOGGER.debug("LSF QUIC: routed pending connection {}:{} through loopback {}", target.host(), target.port(), loopback);
            return loopback;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Throwable t) {
            boolean fallback;
            try {
                fallback = QuicConfig.CLIENT_FALLBACK_TCP.get();
            } catch (Throwable ignored) {
                fallback = true;
            }
            if (fallback) {
                LsfDiagnosticsManager.recordFallback(LsfFallbackReason.BRIDGE_SETUP_FAILED);
                LOGGER.warn("LSF QUIC: could not prepare loopback bridge for {}:{}; leaving normal TCP path in place", target.host(), target.port(), t);
                return resolved;
            }
            throw new IllegalStateException("LSF QUIC: could not prepare loopback bridge for " + target.host() + ":" + target.port(), t);
        }
    }

    /**
     * Phase 2C pre-connect: complete the QUIC v2 handshake and ALPN check BEFORE a
     * loopback listener is created, so Minecraft Login has not started yet. On success
     * the context is handed off by the loopback port the game Connection will dial.
     * Returns null only for an ordinary, fallback-allowed unavailability; a security
     * failure throws IllegalStateException (which the caller never converts to TCP).
     */
    private static InetSocketAddress tryPacketAwarePreflight(
            PendingTarget target,
            InetSocketAddress dialTarget,
            PinRotationPolicy logicalPolicy
    ) {
        QuicConnectionNegotiator.Negotiated negotiated;
        try {
            negotiated = negotiatePacketAware(
                    target.host(),
                    target.port(),
                    dialTarget.getAddress().getHostAddress(),
                    dialTarget.getPort(),
                    logicalPolicy,
                    Duration.ofMillis(QuicConfig.CLIENT_CONNECT_TIMEOUT_MS.get()),
                    Duration.ofMillis(QuicConfig.CLIENT_IDLE_TIMEOUT_MS.get()),
                    ProtocolLimits.PACKET_TRANSPORT
            );
        } catch (QuicSecurityException e) {
            LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "packet-preflight", LsfDiagnosticsManager.failureLabel(e));
            LOGGER.error("LSF QUIC packet-aware security failure for {}:{}; refusing any fallback: {}",
                    target.host(), target.port(), e.getMessage());
            throw new IllegalStateException("LSF QUIC packet-aware security failure for " + target.host() + ":" + target.port(), e);
        } catch (QuicTransportException e) {
            LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "packet-preflight", LsfDiagnosticsManager.failureLabel(e));
            if (!e.fallbackAllowed()) {
                throw new IllegalStateException("LSF QUIC packet-aware negotiation failed for " + target.host() + ":" + target.port(), e);
            }
            LOGGER.info("LSF QUIC packet-aware negotiation unavailable for {}:{} ({}); continuing with the Phase 1/TCP selection path",
                    target.host(), target.port(), e.getMessage());
            return null;
        }

        ServerSocket listener = null;
        InetSocketAddress registeredEndpoint = null;
        try {
            listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            listener.setSoTimeout(LOOPBACK_ACCEPT_TIMEOUT_MS);
            long id = TUNNEL_SEQUENCE.incrementAndGet();
            int loopbackPort = listener.getLocalPort();
            InetSocketAddress loopback = new InetSocketAddress(listener.getInetAddress(), loopbackPort);
            registeredEndpoint = loopback;
            LsfConnectionContextRegistry.registerClientLoopback(loopback, negotiated.context());
            ServerSocket ownedListener = listener;
            Thread.ofPlatform()
                    .daemon()
                    .name("lsf-quic-packet-client-" + id)
                    .start(() -> servePacketAware(ownedListener, target, negotiated, id));
            LOGGER.debug("LSF QUIC packet-aware: routed {}:{} through loopback {} before Login",
                    target.host(), target.port(), loopback);
            return loopback;
        } catch (Throwable t) {
            if (registeredEndpoint != null) {
                // Thread.start (or anything after registration) failed before servePacketAware ran.
                LsfConnectionContextRegistry.takeClientLoopback(registeredEndpoint);
            }
            if (listener != null) {
                try {
                    listener.close();
                } catch (IOException ignored) {
                }
            }
            negotiated.close();
            LOGGER.error("LSF QUIC packet-aware: could not prepare the loopback bridge for {}:{}", target.host(), target.port(), t);
            throw new IllegalStateException("LSF QUIC packet-aware loopback setup failed for " + target.host() + ":" + target.port(), t);
        }
    }

    /**
     * Phase 2D pre-connect: complete ALPN lsf-quic/3 and the five explicit StreamInit
     * handshakes before a loopback listener is created (Minecraft Login has not started).
     * Ordinary unavailability returns null so the caller can try Phase 2C single-stream
     * and then the existing tunnel/TCP path; security failures never return null.
     */
    private static InetSocketAddress tryMultiStreamPreflight(
            PendingTarget target,
            InetSocketAddress dialTarget,
            PinRotationPolicy logicalPolicy
    ) {
        QuicConnectionNegotiator.NegotiatedMulti negotiated;
        try {
            negotiated = negotiateMultiStream(
                    target.host(),
                    target.port(),
                    dialTarget.getAddress().getHostAddress(),
                    dialTarget.getPort(),
                    logicalPolicy,
                    Duration.ofMillis(QuicConfig.CLIENT_CONNECT_TIMEOUT_MS.get()),
                    Duration.ofMillis(QuicConfig.CLIENT_IDLE_TIMEOUT_MS.get()),
                    ProtocolLimits.PACKET_TRANSPORT
            );
        } catch (QuicSecurityException e) {
            LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "multi-preflight", LsfDiagnosticsManager.failureLabel(e));
            LOGGER.error("LSF QUIC multi-stream security failure for {}:{}; refusing any fallback: {}",
                    target.host(), target.port(), e.getMessage());
            throw new IllegalStateException("LSF QUIC multi-stream security failure for " + target.host() + ":" + target.port(), e);
        } catch (QuicTransportException e) {
            LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "multi-preflight", LsfDiagnosticsManager.failureLabel(e));
            if (!e.fallbackAllowed()) {
                throw new IllegalStateException("LSF QUIC multi-stream negotiation failed for " + target.host() + ":" + target.port(), e);
            }
            LOGGER.info("LSF QUIC multi-stream negotiation unavailable for {}:{} ({}); falling back to Phase 2C/TCP selection",
                    target.host(), target.port(), e.getMessage());
            return null;
        }

        ServerSocket listener = null;
        InetSocketAddress registeredEndpoint = null;
        try {
            listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            listener.setSoTimeout(LOOPBACK_ACCEPT_TIMEOUT_MS);
            long id = TUNNEL_SEQUENCE.incrementAndGet();
            int loopbackPort = listener.getLocalPort();
            InetSocketAddress loopback = new InetSocketAddress(listener.getInetAddress(), loopbackPort);
            registeredEndpoint = loopback;
            LsfConnectionContextRegistry.registerClientLoopback(loopback, negotiated.context());
            ServerSocket ownedListener = listener;
            Thread.ofPlatform()
                    .daemon()
                    .name("lsf-quic-multi-client-" + id)
                    .start(() -> serveMultiStream(ownedListener, target, negotiated, id));
            LOGGER.info("LSF QUIC multi-stream preflight ready for {}:{} via ALPN {}; streams={}",
                    target.host(), target.port(), QuicProtocol.ALPN_MULTI_STREAM_V2, negotiated.session().streamIds());
            return loopback;
        } catch (Throwable t) {
            if (registeredEndpoint != null) {
                LsfConnectionContextRegistry.takeClientLoopback(registeredEndpoint);
            }
            if (listener != null) {
                try {
                    listener.close();
                } catch (IOException ignored) {
                }
            }
            negotiated.close();
            LOGGER.error("LSF QUIC multi-stream: could not prepare the loopback bridge for {}:{}", target.host(), target.port(), t);
            throw new IllegalStateException("LSF QUIC multi-stream loopback setup failed for " + target.host() + ":" + target.port(), t);
        }
    }

    private static void serveMultiStream(
            ServerSocket listener,
            PendingTarget target,
            QuicConnectionNegotiator.NegotiatedMulti negotiated,
            long id
    ) {
        int loopbackPort = listener.getLocalPort();
        InetSocketAddress loopbackEndpoint = new InetSocketAddress(listener.getInetAddress(), loopbackPort);
        try (listener) {
            Socket local;
            try {
                local = listener.accept();
            } catch (SocketTimeoutException e) {
                LOGGER.warn("LSF QUIC multi-stream: Minecraft did not connect to loopback for {}:{} within {} ms; closing negotiated session",
                        target.host(), target.port(), LOOPBACK_ACCEPT_TIMEOUT_MS);
                return;
            }
            try {
                listener.close();
            } catch (IOException ignored) {
            }
            try (Socket managed = local) {
                managed.setTcpNoDelay(true);
                QuicMultiStreamSession active = negotiated.session();
                LOGGER.info("LSF QUIC multi-stream connected to {}:{} via ALPN {} (streams={}); transport is now immutable for this session",
                        target.host(), target.port(), QuicProtocol.ALPN_MULTI_STREAM_V2, active.streamIds());
                EnumMap<StreamType, FrameInputStream> readers = new EnumMap<>(StreamType.class);
                EnumMap<StreamType, OutputStream> outputs = new EnumMap<>(StreamType.class);
                for (StreamType type : StreamType.values()) {
                    readers.put(type, active.input(type));
                    outputs.put(type, active.stream(type).getOutputStream());
                }
                LsfConnectionMetrics diagnostics = LsfDiagnosticsManager.metricsFor(negotiated.context().id());
                boolean failed = MultiStreamRelay.pump(
                        managed,
                        readers,
                        outputs,
                        active.limits(),
                        () -> active.close(RELAY_ERROR, "client multi-stream relay failed"),
                        "lsf-quic-multi-client-" + id,
                        QuicConfig.multiStreamSpillPolicy(),
                        diagnostics
                );
                if (failed) {
                    LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "multi-relay", "RELAY_ERROR");
                }
                LOGGER.info("LSF QUIC multi-stream session {} for {}:{} ended ({}); frames: {}", id, target.host(), target.port(),
                        failed ? "relay error" : "closed", active.manager().summary());
            }
        } catch (Throwable t) {
            LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "multi-bridge", LsfDiagnosticsManager.failureLabel(t));
            LOGGER.warn("LSF QUIC multi-stream loopback tunnel {} for {}:{} failed: {}", id, target.host(), target.port(), t.toString());
        } finally {
            LsfConnectionContextRegistry.takeClientLoopback(loopbackEndpoint);
            negotiated.close();
        }
    }

    private static void servePacketAware(
            ServerSocket listener,
            PendingTarget target,
            QuicConnectionNegotiator.Negotiated negotiated,
            long id
    ) {
        int loopbackPort = listener.getLocalPort();
        InetSocketAddress loopbackEndpoint = new InetSocketAddress(listener.getInetAddress(), loopbackPort);
        try (listener) {
            Socket local;
            try {
                local = listener.accept();
            } catch (SocketTimeoutException e) {
                LOGGER.warn("LSF QUIC packet-aware: Minecraft did not connect to loopback for {}:{} within {} ms; closing negotiated session",
                        target.host(), target.port(), LOOPBACK_ACCEPT_TIMEOUT_MS);
                return;
            }
            try {
                listener.close();
            } catch (IOException ignored) {
            }
            try (Socket managed = local) {
                managed.setTcpNoDelay(true);
                QuicClientSession active = negotiated.session();
                LOGGER.info("LSF QUIC packet-aware connected to {}:{} via ALPN {} (stream {}); transport is now immutable for this session",
                        target.host(), target.port(), QuicProtocol.ALPN_PACKET_V2, active.streamId());
                boolean failed = StreamRelay.pump(
                        managed,
                        active.stream().getInputStream(),
                        active.stream().getOutputStream(),
                        () -> {
                            try {
                                active.stream().getOutputStream().close();
                            } catch (IOException ignored) {
                            }
                        },
                        () -> negotiated.context().close(),
                        "lsf-quic-packet-client-" + id
                );
                if (failed) {
                    LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "packet-relay", "RELAY_ERROR");
                }
                LOGGER.info("LSF QUIC packet-aware session {} for {}:{} ended ({})", id, target.host(), target.port(),
                        failed ? "relay error" : "closed");
            }
        } catch (Throwable t) {
            LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "packet-bridge", LsfDiagnosticsManager.failureLabel(t));
            LOGGER.warn("LSF QUIC packet-aware loopback tunnel {} for {}:{} failed: {}", id, target.host(), target.port(), t.toString());
        } finally {
            // No-op if channelActive already took it. Otherwise remove a stale hand-off
            // so a future unrelated loopback connection on this port cannot claim the context.
            LsfConnectionContextRegistry.takeClientLoopback(loopbackEndpoint);
            negotiated.close();
        }
    }
    private static PinSelection findPinPolicy(String host, int port, boolean fallbackTcp) {
        List<? extends String> entries;
        try {
            entries = QuicConfig.CLIENT_TRUSTED_SERVER_PINS.get();
        } catch (Throwable t) {
            LOGGER.warn("LSF QUIC: could not read client.trusted_server_pins: {}", t.toString());
            entries = null;
        }
        return selectPin(entries, host, port, fallbackTcp);
    }

    /**
     * Bridge seam for the raw tunnel path (package-private for Pin routing tests).
     * Always dials with the complete rotation policy so the previous pin and its expiry
     * survive endpoint unbinding; never uses the legacy single-fingerprint overload.
     */
    static QuicClientSession connectQuicTunnel(String dialHost, int dialPort, PinRotationPolicy logicalPolicy,
                                               QuicClientOptions options) throws QuicTransportException {
        return QuicClientTransport.connect(dialHost, dialPort, logicalPolicy.withoutEndpointBinding(), options);
    }

    /** Bridge seam for the packet-aware preflight path (package-private for Pin routing tests). */
    static QuicConnectionNegotiator.Negotiated negotiatePacketAware(
            String logicalHost, int logicalPort, String dialHost, int dialPort,
            PinRotationPolicy logicalPolicy, Duration connectTimeout, Duration idleTimeout, ProtocolLimits limits)
            throws QuicTransportException {
        return QuicConnectionNegotiator.negotiatePacketV2(logicalHost, logicalPort, dialHost, dialPort,
                logicalPolicy, connectTimeout, idleTimeout, limits);
    }

    /** Bridge seam for the multi-stream preflight path (package-private for Pin routing tests). */
    static QuicConnectionNegotiator.NegotiatedMulti negotiateMultiStream(
            String logicalHost, int logicalPort, String dialHost, int dialPort,
            PinRotationPolicy logicalPolicy, Duration connectTimeout, Duration idleTimeout, ProtocolLimits limits)
            throws QuicTransportException {
        return QuicConnectionNegotiator.negotiateMultiStreamV2(logicalHost, logicalPort, dialHost, dialPort,
                logicalPolicy, connectTimeout, idleTimeout, limits);
    }

    private static void serve(
            ServerSocket listener,
            PendingTarget target,
            InetSocketAddress dialTarget,
            PinRotationPolicy pin,
            boolean fallbackTcp,
            long id
    ) {
        try (listener) {
            Socket local;
            try {
                local = listener.accept();
            } catch (SocketTimeoutException e) {
                LOGGER.warn("LSF QUIC: Minecraft did not connect to the loopback bridge for {}:{} within {} ms; giving up",
                        target.host(), target.port(), LOOPBACK_ACCEPT_TIMEOUT_MS);
                return;
            }
            // Only the Minecraft client that just received this address may use the tunnel.
            try {
                listener.close();
            } catch (IOException ignored) {
            }
            try (Socket managed = local) {
                managed.setTcpNoDelay(true);
                handleAccepted(managed, target, dialTarget, pin, fallbackTcp, id);
            }
        } catch (Throwable t) {
            LOGGER.warn("LSF QUIC: loopback tunnel {} failed: {}", id, t.toString());
        }
    }

    private static void handleAccepted(
            Socket local,
            PendingTarget target,
            InetSocketAddress dialTarget,
            PinRotationPolicy logicalPolicy,
            boolean fallbackTcp,
            long id
    ) {
        String targetLabel = target.host() + ":" + target.port();
        String dialHost = dialTarget.getAddress().getHostAddress();
        int dialPort = dialTarget.getPort();
        QuicClientSession session;
        try {
            QuicClientOptions options = QuicClientOptions.builder()
                    .alpn(QuicProtocol.ALPN)
                    .connectTimeout(Duration.ofMillis(QuicConfig.CLIENT_CONNECT_TIMEOUT_MS.get()))
                    .idleTimeout(Duration.ofMillis(QuicConfig.CLIENT_IDLE_TIMEOUT_MS.get()))
                    .build();
            // The pin was selected for the logical user-entered address above. Once selected,
            // the same fingerprint authenticates the already-resolved physical destination.
            // Phase 4E: the optional previous pin and its expiry are preserved unchanged.
            session = connectQuicTunnel(dialHost, dialPort, logicalPolicy, options);
        } catch (QuicTransportException e) {
            LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "tunnel-connect", LsfDiagnosticsManager.failureLabel(e));
            // No Minecraft byte has been copied from the local socket yet; only here is TCP
            // fallback permitted. A certificate/security failure never falls back.
            if (!e.fallbackAllowed()) {
                LOGGER.error("LSF QUIC certificate/security failure for {}; refusing TCP fallback: {}", targetLabel, e.getMessage());
                return;
            }
            LOGGER.info("LSF QUIC unavailable for {} ({}); {}", targetLabel, e.getMessage(),
                    fallbackTcp ? "falling back to TCP" : "fallback_tcp=false, closing connection");
            if (fallbackTcp) {
                LsfDiagnosticsManager.recordFallback(LsfFallbackReason.PREFLIGHT_UNAVAILABLE);
                tcpFallback(local, target, dialTarget, id);
            }
            return;
        } catch (Throwable t) {
            LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "tunnel-connect", LsfDiagnosticsManager.failureLabel(t));
            LOGGER.error("LSF QUIC unexpected failure before a session was established for {}; {}", targetLabel, t.toString(), t);
            if (fallbackTcp) {
                LsfDiagnosticsManager.recordFallback(LsfFallbackReason.UNEXPECTED_PRE_SESSION_FAILURE);
                LOGGER.warn("LSF QUIC: using TCP fallback after unexpected pre-session failure for {}", targetLabel);
                tcpFallback(local, target, dialTarget, id);
            }
            return;
        }

        // From this point a QUIC session exists. Never fall back to TCP mid-session, even
        // if the relay fails unexpectedly; that would duplicate an already-started Minecraft
        // login with different transport semantics.
        try (QuicClientSession active = session) {
            LOGGER.info("LSF QUIC connected to {} via QUIC ({}:{}); stream {}", targetLabel, dialHost, dialPort, active.streamId());
            boolean failed = StreamRelay.pump(
                    local,
                    active.stream().getInputStream(),
                    active.stream().getOutputStream(),
                    () -> {
                        try {
                            active.stream().getOutputStream().close();
                        } catch (IOException ignored) {
                        }
                    },
                    () -> {
                        try {
                            active.close(RELAY_ERROR, "client relay failed");
                        } catch (Throwable ignored) {
                        }
                    },
                    "lsf-quic-client-" + id
            );
            if (failed) {
                LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "tunnel-relay", "RELAY_ERROR");
            }
            LOGGER.info("LSF QUIC session {} for {} ended ({})", id, targetLabel, failed ? "relay error" : "closed");
        } catch (Throwable t) {
            LOGGER.warn("LSF QUIC session {} for {} ended unexpectedly; no TCP fallback after session establishment: {}",
                    id, targetLabel, t.toString(), t);
        }
    }

    private static void tcpFallback(Socket local, PendingTarget target, InetSocketAddress dialTarget, long id) {
        String targetLabel = target.host() + ":" + target.port();
        try (Socket remote = new Socket()) {
            remote.setTcpNoDelay(true);
            remote.connect(dialTarget, FALLBACK_TCP_CONNECT_TIMEOUT_MS);
            LOGGER.info("LSF TCP fallback connected to {} ({}:{}); transport for this session is TCP", targetLabel,
                    dialTarget.getAddress().getHostAddress(), dialTarget.getPort());
            boolean failed = StreamRelay.pump(
                    local,
                    remote.getInputStream(),
                    remote.getOutputStream(),
                    () -> {
                        try {
                            remote.shutdownOutput();
                        } catch (IOException ignored) {
                        }
                    },
                    () -> {
                        try {
                            remote.close();
                        } catch (IOException ignored) {
                        }
                    },
                    "lsf-tcp-fallback-" + id
            );
            if (failed) {
                LOGGER.debug("LSF TCP fallback {} for {} ended with a relay error", id, targetLabel);
            }
        } catch (IOException e) {
            LsfDiagnosticsManager.recordFailure(LsfRole.CLIENT, "tcp-fallback", LsfDiagnosticsManager.failureLabel(e));
            LOGGER.warn("LSF TCP fallback to {} failed: {}", targetLabel, e.toString());
        }
    }
}

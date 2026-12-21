package top.lsfstudio.quic.connection;

import tech.kwik.core.QuicConnection;
import top.lsfstudio.quic.diagnostics.LsfConnectionMetrics;
import top.lsfstudio.quic.diagnostics.LsfDiagnosticsManager;
import top.lsfstudio.quic.diagnostics.LsfQuicStatsSource;
import top.lsfstudio.quic.diagnostics.LsfRole;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.transport.CertificatePin;
import top.lsfstudio.quic.transport.PinRotationPolicy;
import top.lsfstudio.quic.transport.QuicClientOptions;
import top.lsfstudio.quic.transport.QuicClientSession;
import top.lsfstudio.quic.transport.QuicClientTransport;
import top.lsfstudio.quic.transport.QuicMultiStreamSession;
import top.lsfstudio.quic.transport.QuicSecurityException;
import top.lsfstudio.quic.transport.QuicTransportException;
import top.lsfstudio.quic.transport.SecurityFailureReason;

import java.time.Duration;
import java.util.Objects;

/**
 * Client-side pre-connect negotiation for the Packet-aware transport.
 *
 * <p>This class only performs the QUIC handshake and capability gate. The gate is the
 * distinct ALPN token {@link QuicProtocol#ALPN_PACKET_V2}; a server that only offers
 * the Phase 1 tunnel or plain TCP cannot satisfy it. It deliberately does NOT fall back
 * by itself: the caller decides whether an ordinary {@link QuicTransportException}
 * may go to the old tunnel/TCP, while security failures never may.</p>
 *
 * <p>The returned context starts NEGOTIATING and is marked ACTIVE once the session
 * exists. It must be handed to the game {@code Connection} before Minecraft Login
 * starts (see {@link LsfConnectionContextRegistry}) and closed with that connection.</p>
 */
public final class QuicConnectionNegotiator {
    private QuicConnectionNegotiator() {
    }

    /** Result of a successful preflight. Closing it closes the QUIC session through its context. */
    public record Negotiated(QuicClientSession session, LsfConnectionContext context) implements AutoCloseable {
        public Negotiated {
            Objects.requireNonNull(session, "session");
            Objects.requireNonNull(context, "context");
        }

        @Override
        public void close() {
            try {
                context.close();
            } finally {
                if (session.isOpen()) {
                    session.close();
                }
            }
        }
    }

    /** Result of a successful Phase 2D preflight. Closing it closes the multi-stream session. */
    public record NegotiatedMulti(QuicMultiStreamSession session, LsfConnectionContext context) implements AutoCloseable {
        public NegotiatedMulti {
            Objects.requireNonNull(session, "session");
            Objects.requireNonNull(context, "context");
        }

        @Override
        public void close() {
            try {
                context.close();
            } finally {
                if (session.isOpen()) {
                    session.close();
                }
            }
        }
    }

    /**
     * Phase 2D: opens ALPN {@code lsf-quic/3}, explicitly initializes all five logical
     * streams (each has its own StreamInit handshake), and returns an active multi-stream
     * context. Callers must not start Minecraft Login until this returns.
     *
     * @param logicalHost host the user entered; stored in the context and used for logs
     * @param logicalPort port the user entered; stored in the context and used for logs
     * @param dialHost    already-resolved host/IP actually dialled
     * @param dialPort    actually dialled port
     * @param logicalPin  pin selected for logicalHost:logicalPort; its fingerprint authenticates dialHost:dialPort
     */
    public static NegotiatedMulti negotiateMultiStreamV2(
            String logicalHost,
            int logicalPort,
            String dialHost,
            int dialPort,
            CertificatePin logicalPin,
            Duration connectTimeout,
            Duration idleTimeout,
            ProtocolLimits limits
    ) throws QuicTransportException {
        Objects.requireNonNull(logicalPin, "logicalPin");
        return negotiateMultiStreamV2(logicalHost, logicalPort, dialHost, dialPort,
                PinRotationPolicy.currentOnly(logicalPin), connectTimeout, idleTimeout, limits);
    }

    /**
     * Phase 4E overload: {@code logicalPolicy} is the current-plus-optional-previous policy
     * selected for the user-visible logical endpoint. Its pins are checked against that
     * endpoint and then rebound to the already-resolved physical dial target without
     * losing the previous pin's expiry. No pin can be added from the handshake.
     */
    public static NegotiatedMulti negotiateMultiStreamV2(
            String logicalHost,
            int logicalPort,
            String dialHost,
            int dialPort,
            PinRotationPolicy logicalPolicy,
            Duration connectTimeout,
            Duration idleTimeout,
            ProtocolLimits limits
    ) throws QuicTransportException {
        Objects.requireNonNull(logicalHost, "logicalHost");
        Objects.requireNonNull(dialHost, "dialHost");
        Objects.requireNonNull(logicalPolicy, "logicalPolicy");
        Objects.requireNonNull(connectTimeout, "connectTimeout");
        Objects.requireNonNull(idleTimeout, "idleTimeout");
        Objects.requireNonNull(limits, "limits");
        if (logicalPort < 1 || logicalPort > 65535 || dialPort < 1 || dialPort > 65535) {
            throw new IllegalArgumentException("ports must be in 1..65535");
        }
        if (!logicalPolicy.appliesTo(logicalHost, logicalPort)) {
            throw new QuicSecurityException(SecurityFailureReason.PIN_SCOPE_MISMATCH,
                    "Certificate pin policy is not scoped to the logical endpoint "
                            + logicalHost + ":" + logicalPort);
        }
        Duration initTimeout = connectTimeout.compareTo(Duration.ofSeconds(5)) < 0
                ? Duration.ofSeconds(5) : connectTimeout;
        QuicClientOptions options = QuicClientOptions.builder()
                .alpn(QuicProtocol.ALPN_MULTI_STREAM_V2)
                .connectTimeout(connectTimeout)
                .idleTimeout(idleTimeout)
                .build();
        PinRotationPolicy dialPolicy = logicalPolicy.withoutEndpointBinding();
        QuicMultiStreamSession session = QuicClientTransport.connectMultiStream(
                dialHost, dialPort, dialPolicy, options, limits, initTimeout);
        LsfConnectionContext context = null;
        try {
            context = LsfConnectionContext.negotiatingMultiStream(
                    logicalHost, logicalPort, limits, session.router(), session::close);
            registerClientDiagnostics(context, logicalHost, logicalPort, session.quicConnection());
            context.deferTransportCloseOnChannelInactive();
            context.markActive();
            return new NegotiatedMulti(session, context);
        } catch (RuntimeException e) {
            if (context != null) {
                context.close();
            }
            session.close();
            throw e;
        }
    }

    /**
     * Opens QUIC with ALPN {@code lsf-quic/2}, creates the initial bidirectional stream and
     * returns an active packet-aware context. {@code logicalPin} is selected for
     * logicalHost:logicalPort and its fingerprint authenticates dialHost:dialPort.
     */
    public static Negotiated negotiatePacketV2(
            String logicalHost,
            int logicalPort,
            String dialHost,
            int dialPort,
            CertificatePin logicalPin,
            Duration connectTimeout,
            Duration idleTimeout,
            ProtocolLimits limits
    ) throws QuicTransportException {
        Objects.requireNonNull(logicalPin, "logicalPin");
        return negotiatePacketV2(logicalHost, logicalPort, dialHost, dialPort,
                PinRotationPolicy.currentOnly(logicalPin), connectTimeout, idleTimeout, limits);
    }

    /**
     * Phase 4E overload: applies the same current-plus-time-bounded-previous policy as the
     * raw tunnelling path. A pin/previous-pin expiry failure remains a
     * {@link QuicSecurityException} and never becomes fallback-allowed.
     */
    public static Negotiated negotiatePacketV2(
            String logicalHost,
            int logicalPort,
            String dialHost,
            int dialPort,
            PinRotationPolicy logicalPolicy,
            Duration connectTimeout,
            Duration idleTimeout,
            ProtocolLimits limits
    ) throws QuicTransportException {
        Objects.requireNonNull(logicalHost, "logicalHost");
        Objects.requireNonNull(dialHost, "dialHost");
        Objects.requireNonNull(logicalPolicy, "logicalPolicy");
        Objects.requireNonNull(connectTimeout, "connectTimeout");
        Objects.requireNonNull(idleTimeout, "idleTimeout");
        Objects.requireNonNull(limits, "limits");
        if (logicalPort < 1 || logicalPort > 65535 || dialPort < 1 || dialPort > 65535) {
            throw new IllegalArgumentException("ports must be in 1..65535");
        }
        if (!logicalPolicy.appliesTo(logicalHost, logicalPort)) {
            throw new QuicSecurityException(SecurityFailureReason.PIN_SCOPE_MISMATCH,
                    "Certificate pin policy is not scoped to the logical endpoint "
                            + logicalHost + ":" + logicalPort);
        }

        QuicClientOptions options = QuicClientOptions.builder()
                .alpn(QuicProtocol.ALPN_PACKET_V2)
                .connectTimeout(connectTimeout)
                .idleTimeout(idleTimeout)
                .build();
        // The pin was selected for the user-visible endpoint; the same fingerprint is the identity of the resolved one.
        PinRotationPolicy dialPolicy = logicalPolicy.withoutEndpointBinding();
        QuicClientSession session = QuicClientTransport.connect(dialHost, dialPort, dialPolicy, options);
        LsfConnectionContext context = null;
        try {
            context = LsfConnectionContext.negotiating(
                    TransportMode.QUIC_PACKET_V2, logicalHost, logicalPort, limits, session::close);
            registerClientDiagnostics(context, logicalHost, logicalPort, session.quicConnection());
            context.deferTransportCloseOnChannelInactive();
            context.markActive();
            return new Negotiated(session, context);
        } catch (RuntimeException e) {
            if (context != null) {
                context.close();
            }
            session.close();
            throw e;
        }
    }

    /** Phase 5A: attach in-memory client diagnostics before the context becomes visible to Minecraft. */
    private static void registerClientDiagnostics(LsfConnectionContext context, String logicalHost,
                                                  int logicalPort, QuicConnection connection) {
        LsfConnectionMetrics metrics = LsfDiagnosticsManager.attachContext(context, LsfRole.CLIENT);
        metrics.attachQuicStats(LsfQuicStatsSource.of(connection));
        metrics.setReconnectOrdinal(LsfDiagnosticsManager.recordClientSessionEstablished(logicalHost, logicalPort));
    }
}
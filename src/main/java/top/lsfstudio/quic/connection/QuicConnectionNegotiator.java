package top.lsfstudio.quic.connection;

import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.transport.CertificatePin;
import top.lsfstudio.quic.transport.QuicClientOptions;
import top.lsfstudio.quic.transport.QuicClientSession;
import top.lsfstudio.quic.transport.QuicClientTransport;
import top.lsfstudio.quic.transport.QuicMultiStreamSession;
import top.lsfstudio.quic.transport.QuicTransportException;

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
     * Opens QUIC with ALPN {@code lsf-quic/2}, creates the initial bidirectional stream and
     * returns an active packet-aware context.
     *
     * @param logicalHost host the user entered; stored in the context and used for logs
     * @param logicalPort port the user entered; stored in the context and used for logs
     * @param dialHost    already-resolved host/IP actually dialled
     * @param dialPort    actually dialled port
     * @param logicalPin  pin selected for logicalHost:logicalPort; its fingerprint authenticates dialHost:dialPort
     */
    /**
     * Phase 2D: opens ALPN {@code lsf-quic/3}, explicitly initializes all five logical
     * streams (each has its own StreamInit handshake), and returns an active multi-stream
     * context. Callers must not start Minecraft Login until this returns.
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
        Objects.requireNonNull(logicalHost, "logicalHost");
        Objects.requireNonNull(dialHost, "dialHost");
        Objects.requireNonNull(logicalPin, "logicalPin");
        Objects.requireNonNull(connectTimeout, "connectTimeout");
        Objects.requireNonNull(idleTimeout, "idleTimeout");
        Objects.requireNonNull(limits, "limits");
        if (logicalPort < 1 || logicalPort > 65535 || dialPort < 1 || dialPort > 65535) {
            throw new IllegalArgumentException("ports must be in 1..65535");
        }
        Duration initTimeout = connectTimeout.compareTo(Duration.ofSeconds(5)) < 0
                ? Duration.ofSeconds(5) : connectTimeout;
        QuicClientOptions options = QuicClientOptions.builder()
                .alpn(QuicProtocol.ALPN_MULTI_STREAM_V2)
                .connectTimeout(connectTimeout)
                .idleTimeout(idleTimeout)
                .build();
        CertificatePin dialPin = CertificatePin.ofHex(logicalPin.hex());
        QuicMultiStreamSession session = QuicClientTransport.connectMultiStream(
                dialHost, dialPort, dialPin, options, limits, initTimeout);
        try {
            LsfConnectionContext context = LsfConnectionContext.negotiatingMultiStream(
                    logicalHost, logicalPort, limits, session.router(), session::close);
            context.deferTransportCloseOnChannelInactive();
            context.markActive();
            return new NegotiatedMulti(session, context);
        } catch (RuntimeException e) {
            session.close();
            throw e;
        }
    }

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
        Objects.requireNonNull(logicalHost, "logicalHost");
        Objects.requireNonNull(dialHost, "dialHost");
        Objects.requireNonNull(logicalPin, "logicalPin");
        Objects.requireNonNull(connectTimeout, "connectTimeout");
        Objects.requireNonNull(idleTimeout, "idleTimeout");
        Objects.requireNonNull(limits, "limits");
        if (logicalPort < 1 || logicalPort > 65535 || dialPort < 1 || dialPort > 65535) {
            throw new IllegalArgumentException("ports must be in 1..65535");
        }

        QuicClientOptions options = QuicClientOptions.builder()
                .alpn(QuicProtocol.ALPN_PACKET_V2)
                .connectTimeout(connectTimeout)
                .idleTimeout(idleTimeout)
                .build();
        // The pin was selected for the user-visible endpoint; the same fingerprint is the identity of the resolved one.
        CertificatePin dialPin = CertificatePin.ofHex(logicalPin.hex());
        QuicClientSession session = QuicClientTransport.connect(dialHost, dialPort, dialPin, options);
        try {
            LsfConnectionContext context = LsfConnectionContext.negotiating(
                    TransportMode.QUIC_PACKET_V2, logicalHost, logicalPort, limits, session::close);
            context.deferTransportCloseOnChannelInactive();
            context.markActive();
            return new Negotiated(session, context);
        } catch (RuntimeException e) {
            session.close();
            throw e;
        }
    }
}
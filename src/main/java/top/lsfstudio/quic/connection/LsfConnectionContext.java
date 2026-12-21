package top.lsfstudio.quic.connection;

import top.lsfstudio.quic.diagnostics.LsfDiagnosticsManager;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.stream.LsfStreamRouter;

import javax.annotation.Nullable;
import java.net.InetSocketAddress;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Mutable lifecycle state that belongs to exactly one negotiated connection.
 * It is created for a successful pre-login negotiation, attaches to the Netty
 * channel for that connection, and is closed with it. No packet path may look up
 * a single global context; the only static hand-off is the short-lived registry
 * keyed by the loopback endpoint port.
 */
public final class LsfConnectionContext implements AutoCloseable {
    public enum State {
        NEGOTIATING,
        ACTIVE,
        CLOSED
    }

    private static final AtomicLong IDS = new AtomicLong();

    private final long id;
    private final TransportMode mode;
    private final String targetHost;
    private final int targetPort;
    /** Observed initial UDP source endpoint from Kwik; null for client/manual contexts and the legacy raw tunnel. */
    @Nullable
    private final InetSocketAddress remoteAddress;
    private final ProtocolLimits limits;
    private final Runnable closeAction;
    private final LsfStreamRouter streamRouter;
    private final AtomicReference<State> state = new AtomicReference<>(State.NEGOTIATING);
    private final AtomicLong nextOutboundSequence = new AtomicLong(Frame.SEQUENCE_START);
    private final AtomicLong expectedInboundSequence = new AtomicLong(Frame.SEQUENCE_START);
    private final AtomicBoolean closeActionRan = new AtomicBoolean(false);
    /** Client relay contexts keep the QUIC session alive after the Minecraft channel closes so the relay can drain/FIN. */
    private volatile boolean deferTransportCloseOnChannelInactive;

    private LsfConnectionContext(
            TransportMode mode,
            String targetHost,
            int targetPort,
            @Nullable InetSocketAddress remoteAddress,
            ProtocolLimits limits,
            Runnable closeAction,
            LsfStreamRouter streamRouter
    ) {
        this.id = IDS.incrementAndGet();
        this.mode = Objects.requireNonNull(mode, "mode");
        if (targetHost == null || targetHost.isBlank()) {
            throw new IllegalArgumentException("targetHost must not be blank");
        }
        if (targetPort < 1 || targetPort > 65535) {
            throw new IllegalArgumentException("targetPort must be in 1..65535, got " + targetPort);
        }
        if (remoteAddress != null && remoteAddress.getAddress() == null) {
            throw new IllegalArgumentException("remoteAddress must be resolved: " + remoteAddress);
        }
        this.targetHost = targetHost;
        this.targetPort = targetPort;
        this.remoteAddress = remoteAddress;
        this.limits = Objects.requireNonNull(limits, "limits");
        if (mode.isMultiStream() && streamRouter == null) {
            throw new IllegalArgumentException("QUIC_MULTISTREAM_V2 requires a stream router");
        }
        if (!mode.isMultiStream() && streamRouter != null) {
            throw new IllegalArgumentException("Only QUIC_MULTISTREAM_V2 may carry a stream router");
        }
        this.streamRouter = streamRouter;
        this.closeAction = closeAction == null ? () -> { } : closeAction;
    }

    /** Creates a context in the NEGOTIATING state. It only becomes ACTIVE after attach/handshake succeeds. */
    public static LsfConnectionContext negotiating(
            TransportMode mode,
            String targetHost,
            int targetPort,
            ProtocolLimits limits,
            Runnable closeAction
    ) {
        return new LsfConnectionContext(mode, targetHost, targetPort, null, limits, closeAction, null);
    }

    /**
     * Server-only variant: binds the initial UDP source endpoint that Kwik observed to this one
     * connection's context. The caller must obtain the value from
     * {@code ServerConnection#getInitialRemoteAddress()} for the accepted QUIC connection, never
     * from Minecraft packet fields. This observed transport endpoint is not an authenticated
     * account identity (Kwik accepts early data / 0-RTT by default, so the application protocol can
     * start before the handshake is fully confirmed).
     */
    public static LsfConnectionContext negotiating(
            TransportMode mode,
            String targetHost,
            int targetPort,
            ProtocolLimits limits,
            Runnable closeAction,
            InetSocketAddress remoteAddress
    ) {
        return new LsfConnectionContext(mode, targetHost, targetPort,
                Objects.requireNonNull(remoteAddress, "remoteAddress"), limits, closeAction, null);
    }

    /** Phase 2D context: per-stream sequences live in the stream router's manager. */
    public static LsfConnectionContext negotiatingMultiStream(
            String targetHost,
            int targetPort,
            ProtocolLimits limits,
            LsfStreamRouter streamRouter,
            Runnable closeAction
    ) {
        return new LsfConnectionContext(TransportMode.QUIC_MULTISTREAM_V2, targetHost, targetPort, null, limits,
                closeAction, Objects.requireNonNull(streamRouter, "streamRouter"));
    }

    /**
     * Server-only Phase 2D variant carrying the Kwik-observed initial UDP source endpoint for this
     * QUIC connection. All five logical stream contexts share this one value through the group's
     * connection. This is an observed transport endpoint, not an authenticated account identity.
     */
    public static LsfConnectionContext negotiatingMultiStream(
            String targetHost,
            int targetPort,
            ProtocolLimits limits,
            LsfStreamRouter streamRouter,
            Runnable closeAction,
            InetSocketAddress remoteAddress
    ) {
        return new LsfConnectionContext(TransportMode.QUIC_MULTISTREAM_V2, targetHost, targetPort,
                Objects.requireNonNull(remoteAddress, "remoteAddress"), limits, closeAction,
                Objects.requireNonNull(streamRouter, "streamRouter"));
    }

    /**
     * Read-only initial UDP source endpoint observed by the server for this connection. Null for
     * client contexts and legacy raw-tunnel/unknown transports. This value is fixed at construction
     * and is never populated from a Minecraft client field.
     *
     * <p>It is not proof of account identity and must not be described as an authenticated or
     * unforgeable identity: Kwik accepts early data (0-RTT) by default and may start the
     * application protocol before the TLS handshake is fully confirmed. Treat it only as the
     * server-observed initial UDP endpoint; no consumer in this change uses it for authorization.</p>
     */
    @Nullable
    public InetSocketAddress remoteAddress() {
        return remoteAddress;
    }

    /** Local-only identifier for logs/diagnostics. Never sent over the network. */
    public long id() {
        return id;
    }

    public TransportMode mode() {
        return mode;
    }

    public String targetHost() {
        return targetHost;
    }

    public int targetPort() {
        return targetPort;
    }

    public ProtocolLimits limits() {
        return limits;
    }

    public State state() {
        return state.get();
    }

    public boolean isPacketAware() {
        return mode.isPacketAware();
    }

    public boolean isActive() {
        return state.get() == State.ACTIVE;
    }

    public boolean isClosed() {
        return state.get() == State.CLOSED;
    }

    public boolean isMultiStream() {
        return streamRouter != null;
    }

    public LsfStreamRouter streamRouter() {
        return streamRouter;
    }

    /** Makes a negotiated context usable by the packet pipeline. Idempotent while ACTIVE. */
    public void markActive() {
        while (true) {
            State current = state.get();
            if (current == State.ACTIVE) {
                return;
            }
            if (current != State.NEGOTIATING) {
                throw new IllegalStateException("Cannot activate context " + id + " in state " + current);
            }
            if (state.compareAndSet(State.NEGOTIATING, State.ACTIVE)) {
                return;
            }
        }
    }

    /**
     * Reserves the next outbound Frame sequence for this connection and direction.
     * Valid values are 1..0xFFFFFFFF; 0 is reserved for an absent dependency and is skipped.
     */
    public long allocateOutboundSequence() {
        requirePacketAware("allocateOutboundSequence");
        requireSingleStream("allocateOutboundSequence");
        ensureOpen();
        while (true) {
            long current = nextOutboundSequence.get();
            long next = current == Frame.MAX_UINT32 ? Frame.SEQUENCE_START : current + 1;
            if (nextOutboundSequence.compareAndSet(current, next)) {
                return current;
            }
        }
    }

    /**
     * Checks that an inbound sequence is exactly the next expected value for this connection.
     * A single reliable QUIC stream delivers in order, so mismatch is a protocol error.
     */
    public boolean acceptInboundSequence(long sequence) {
        requirePacketAware("acceptInboundSequence");
        requireSingleStream("acceptInboundSequence");
        ensureOpen();
        while (true) {
            long expected = expectedInboundSequence.get();
            if (sequence != expected) {
                return false;
            }
            long next = expected == Frame.MAX_UINT32 ? Frame.SEQUENCE_START : expected + 1;
            if (expectedInboundSequence.compareAndSet(expected, next)) {
                return true;
            }
        }
    }

    public long expectedInboundSequence() {
        return expectedInboundSequence.get();
    }

    private void requireSingleStream(String operation) {
        if (isMultiStream()) {
            throw new IllegalStateException(operation + " is per-stream in QUIC_MULTISTREAM_V2; use LsfStreamRouter");
        }
    }

    private void requirePacketAware(String operation) {
        if (!mode.isPacketAware()) {
            throw new IllegalStateException(operation + " requires a packet-aware transport mode, got " + mode);
        }
    }

    private void ensureOpen() {
        if (isClosed()) {
            throw new IllegalStateException("Connection context " + id + " is closed");
        }
    }

    /** Marks a client relay-owned context: channelInactive closes only pipeline state, not the QUIC transport. */
    void deferTransportCloseOnChannelInactive() {
        this.deferTransportCloseOnChannelInactive = true;
    }

    /**
     * Called by the inbound adapter on Netty channelInactive. For client relay-owned contexts the
     * QUIC session must stay open until the loopback relay drains outbound queues and sends FINs;
     * QuicConnectionNegotiator's Negotiated.close()/serve finally closes the session after pump()
     * returns. All other contexts keep the original immediate close behavior.
     */
    public void onChannelInactive() {
        if (deferTransportCloseOnChannelInactive) {
            state.set(State.CLOSED);
            LsfDiagnosticsManager.onContextClosed(id);
            return;
        }
        close();
    }

    /**
     * Marks context CLOSED and runs its close action at most once. The action is tracked
     * independently from state: a client relay context already marked CLOSED by
     * onChannelInactive must still allow an explicit close()/remoteAbort to close the QUIC
     * session (e.g. 2C StreamRelay failure after channelInactive).
     */
    @Override
    public void close() {
        state.set(State.CLOSED);
        LsfDiagnosticsManager.onContextClosed(id);
        if (closeActionRan.compareAndSet(false, true)) {
            try {
                closeAction.run();
            } catch (RuntimeException ignored) {
                // Closing a transport is best effort; the context must remain closed.
            }
        }
    }

    @Override
    public String toString() {
        return "LsfConnectionContext[id=" + id + ", mode=" + mode + ", target=" + targetHost + ':' + targetPort
                + ", state=" + state.get() + ']';
    }
}

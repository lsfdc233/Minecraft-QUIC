package top.lsfstudio.quic.stream;

import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamInit;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * State machine for the five logical streams of ONE QUIC connection (or one side of it).
 * It handles the explicit StreamInit handshake and per-stream contexts; physical QUIC
 * stream I/O is owned by the transport integration layer.
 */
public final class LsfStreamManager implements AutoCloseable {
    public enum Role { CLIENT, SERVER }

    public enum State {
        INITIALIZING,
        READY,
        CLOSED
    }

    private final Role role;
    private final byte[] connectionNonce;
    private final ProtocolLimits limits;
    private final EnumMap<StreamType, LsfStreamContext> streams = new EnumMap<>(StreamType.class);
    private final AtomicReference<State> state = new AtomicReference<>(State.INITIALIZING);

    public LsfStreamManager(Role role, byte[] connectionNonce, ProtocolLimits limits) {
        this.role = Objects.requireNonNull(role, "role");
        Objects.requireNonNull(connectionNonce, "connectionNonce");
        if (connectionNonce.length != StreamInit.NONCE_SIZE) {
            throw new IllegalArgumentException("connectionNonce must be exactly " + StreamInit.NONCE_SIZE + " bytes");
        }
        this.connectionNonce = connectionNonce.clone();
        this.limits = Objects.requireNonNull(limits, "limits");
        for (StreamType type : StreamType.values()) {
            streams.put(type, new LsfStreamContext(type));
        }
    }

    public Role role() {
        return role;
    }

    public byte[] connectionNonce() {
        return connectionNonce.clone();
    }

    public ProtocolLimits limits() {
        return limits;
    }

    public State state() {
        return state.get();
    }

    /** READY only while all five logical streams remain OPEN. */
    public boolean isReady() {
        return state.get() == State.READY && allOpen();
    }

    /** One-line per-stream data counters for end-of-session diagnostics. */
    public String summary() {
        StringBuilder builder = new StringBuilder();
        for (StreamType type : StreamType.values()) {
            LsfStreamContext context = streams.get(type);
            if (builder.length() > 0) {
                builder.append("; ");
            }
            builder.append(type.name()).append(" outFrames=").append(context.outboundDataFrames())
                    .append(" inFrames=").append(context.inboundDataFrames());
        }
        return builder.toString();
    }

    public LsfStreamContext context(StreamType type) {
        LsfStreamContext context = streams.get(Objects.requireNonNull(type, "type"));
        if (context == null) {
            throw new IllegalArgumentException("Unknown stream type " + type);
        }
        return context;
    }

    /** Snapshot of the five contexts in StreamType order. */
    public Collection<LsfStreamContext> contexts() {
        List<LsfStreamContext> list = new ArrayList<>(StreamType.values().length);
        for (StreamType type : StreamType.values()) {
            list.add(streams.get(type));
        }
        return Collections.unmodifiableList(list);
    }

    /**
     * CLIENT: sends HANDSHAKE REQUEST with the Stream's initial sequence 1 on a fresh
     * logical stream. S1..S4 data must not be sent until the matching response is
     * accepted via {@link #acceptServerResponse(StreamType, Frame)}.
     */
    public Frame beginClientStream(StreamType type) {
        requireRole(Role.CLIENT);
        if (state.get() != State.INITIALIZING) {
            throw new IllegalStateException("Client stream manager is " + state.get());
        }
        LsfStreamContext context = context(type);
        if (context.state() != LsfStreamContext.State.NEW) {
            throw new IllegalStateException("Client stream " + type + " already " + context.state());
        }
        context.markInitializing();
        long sequence = context.allocateOutboundSequence();
        return StreamInit.request(type, connectionNonce).toFrame(sequence);
    }

    /**
     * CLIENT: validates the server's HANDSHAKE response for an initialized stream.
     * Returns true when accepted and OPEN, false when the server sent a valid REJECT
     * (the stream is then REJECTED; the manager never becomes READY).
     */
    public boolean acceptServerResponse(StreamType expectedType, Frame responseFrame) {
        requireRole(Role.CLIENT);
        if (state.get() != State.INITIALIZING) {
            throw new IllegalStateException("Client stream manager is " + state.get());
        }
        StreamInit response = StreamInit.decodeFromFrame(responseFrame);
        if (response.streamType() != expectedType) {
            throw new IllegalArgumentException("Response StreamType " + response.streamType() + " does not match expected " + expectedType);
        }
        if (!Arrays.equals(response.connectionNonce(), connectionNonce)) {
            throw new IllegalArgumentException("Response connectionNonce mismatch");
        }
        LsfStreamContext context = context(expectedType);
        if (context.state() != LsfStreamContext.State.INITIALIZING) {
            throw new IllegalStateException("Client stream " + expectedType + " is not INITIALIZING: " + context.state());
        }
        if (response.messageType() == StreamInit.MessageType.REQUEST) {
            throw new IllegalArgumentException("Expected ACCEPT/REJECT, got REQUEST");
        }
        if (response.messageType() == StreamInit.MessageType.REJECT) {
            context.markRejected();
            return false;
        }
        if (!context.acceptInboundSequence(responseFrame.sequence())) {
            throw new IllegalArgumentException("Unexpected server handshake sequence " + responseFrame.sequence());
        }
        context.markOpen();
        promoteToReadyIfAllOpen();
        return true;
    }

    /**
     * SERVER: handles the first frame of a newly accepted QUIC stream. Returns the
     * HANDSHAKE frame (ACCEPT or REJECT) to write on that new stream. REJECT never
     * modifies an already bound context; malformed/duplicate-init-on-bound-stream
     * cases are handled by the caller before reaching this method.
     */
    public Frame handleServerRequest(Frame requestFrame) {
        requireRole(Role.SERVER);
        StreamInit request = StreamInit.decodeFromFrame(requestFrame);
        if (request.messageType() != StreamInit.MessageType.REQUEST) {
            throw new IllegalArgumentException("Server expected StreamInit REQUEST, got " + request.messageType());
        }
        if (state.get() == State.CLOSED) {
            return reject(request, StreamInit.Status.INVALID_STATE);
        }
        if (state.get() != State.INITIALIZING) {
            // All five streams already bound; a sixth/new stream is not part of this group.
            return reject(request, StreamInit.Status.INVALID_STATE);
        }
        if (!Arrays.equals(request.connectionNonce(), connectionNonce)) {
            return reject(request, StreamInit.Status.NONCE_MISMATCH);
        }
        LsfStreamContext context = context(request.streamType());
        if (context.state() != LsfStreamContext.State.NEW) {
            return reject(request, StreamInit.Status.ALREADY_BOUND);
        }
        context.markInitializing();
        if (!context.acceptInboundSequence(requestFrame.sequence())) {
            throw new IllegalArgumentException("Unexpected client handshake sequence " + requestFrame.sequence());
        }
        long outboundSequence = context.allocateOutboundSequence();
        Frame accept = StreamInit.accept(context.streamType(), connectionNonce).toFrame(outboundSequence);
        context.markOpen();
        promoteToReadyIfAllOpen();
        return accept;
    }

    /** Closes only one logical stream; other contexts remain untouched for the caller's policy. */
    public void closeStream(StreamType type) {
        context(type).close();
    }

    @Override
    public void close() {
        state.set(State.CLOSED);
        for (LsfStreamContext context : streams.values()) {
            context.close();
        }
    }

    private Frame reject(StreamInit request, StreamInit.Status status) {
        return StreamInit.reject(request.streamType(), request.connectionNonce(), status).toFrame(1L);
    }

    private boolean allOpen() {
        for (LsfStreamContext context : streams.values()) {
            if (!context.isOpen()) {
                return false;
            }
        }
        return true;
    }

    private void promoteToReadyIfAllOpen() {
        if (state.get() == State.INITIALIZING && allOpen()) {
            state.compareAndSet(State.INITIALIZING, State.READY);
        }
    }

    private void requireRole(Role expected) {
        if (role != expected) {
            throw new IllegalStateException("Operation requires " + expected + " role but manager is " + role);
        }
    }
}
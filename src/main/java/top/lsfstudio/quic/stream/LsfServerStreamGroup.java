package top.lsfstudio.quic.stream;

import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamInit;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Server-side state for all client-initiated streams belonging to ONE QUIC connection.
 * Create one group per {@code QuicConnection} in the connection-aware transport handler
 * and call {@link #acceptStream(QuicStream)} on the executor for every accepted stream.
 * The first StreamInit REQUEST defines the group nonce; the five logical streams are
 * explicitly bound by their HANDSHAKE frame, never by numeric stream ID or callback order.
 */
public final class LsfServerStreamGroup implements AutoCloseable {
    /** Application error code for protocol violations on one QUIC stream. */
    public static final long PROTOCOL_ERROR = 0x51L;

    private final QuicConnection connection;
    private final ProtocolLimits limits;
    private final Object lock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final EnumMap<StreamType, QuicStream> streams = new EnumMap<>(StreamType.class);
    private final EnumMap<StreamType, FrameInputStream> inputs = new EnumMap<>(StreamType.class);
    private final CompletableFuture<Void> ready = new CompletableFuture<>();
    private LsfStreamManager manager;
    private LsfStreamRouter router;

    public LsfServerStreamGroup(QuicConnection connection, ProtocolLimits limits) {
        this.connection = Objects.requireNonNull(connection, "connection");
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    public QuicConnection connection() {
        return connection;
    }

    public ProtocolLimits limits() {
        return limits;
    }

    public boolean isClosed() {
        return closed.get();
    }

    public boolean isReady() {
        synchronized (lock) {
            return !closed.get() && manager != null && manager.isReady();
        }
    }

    /** Completes normally once all five StreamTypes are explicitly bound and OPEN. */
    public CompletableFuture<Void> readyFuture() {
        return ready;
    }

    public boolean awaitReady(Duration timeout) throws InterruptedException {
        Objects.requireNonNull(timeout, "timeout");
        try {
            ready.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (ExecutionException e) {
            return false;
        }
    }

    public LsfStreamManager manager() {
        synchronized (lock) {
            if (manager == null) {
                throw new IllegalStateException("Group has not received a StreamInit REQUEST yet");
            }
            return manager;
        }
    }

    public LsfStreamRouter router() {
        synchronized (lock) {
            if (router == null) {
                throw new IllegalStateException("Group has not received a StreamInit REQUEST yet");
            }
            return router;
        }
    }

    public QuicStream stream(StreamType type) {
        synchronized (lock) {
            return streams.get(Objects.requireNonNull(type, "type"));
        }
    }

    public FrameInputStream input(StreamType type) {
        synchronized (lock) {
            return inputs.get(Objects.requireNonNull(type, "type"));
        }
    }

    public Map<StreamType, QuicStream> streams() {
        synchronized (lock) {
            return Collections.unmodifiableMap(new EnumMap<>(streams));
        }
    }

    public Map<StreamType, FrameInputStream> inputs() {
        synchronized (lock) {
            return Collections.unmodifiableMap(new EnumMap<>(inputs));
        }
    }

    /**
     * Handles a newly accepted physical stream: reads its first Frame (must be a StreamInit
     * REQUEST), binds it to the group via LsfStreamManager, writes ACCEPT or REJECT on that
     * stream and (for ACCEPT) retains its reader for the later data relay. Blocking; call on
     * a worker thread, never on Kwik's per-connection callback thread.
     */
    public void acceptStream(QuicStream stream) {
        Objects.requireNonNull(stream, "stream");
        if (closed.get()) {
            abortStream(stream);
            return;
        }
        FrameInputStream reader = new FrameInputStream(stream.getInputStream(), limits);
        Frame first;
        try {
            first = reader.readRequired();
        } catch (IOException e) {
            abortStream(stream);
            return;
        }
        StreamInit request;
        try {
            request = StreamInit.decodeFromFrame(first);
        } catch (IllegalArgumentException e) {
            abortStream(stream);
            return;
        }
        if (request.messageType() != StreamInit.MessageType.REQUEST) {
            abortStream(stream);
            return;
        }
        Frame response;
        synchronized (lock) {
            if (closed.get()) {
                abortStream(stream);
                return;
            }
            if (manager == null) {
                manager = new LsfStreamManager(LsfStreamManager.Role.SERVER, request.connectionNonce(), limits);
                router = new LsfStreamRouter(manager);
            }
            response = manager.handleServerRequest(first);
            if (StreamInit.decodeFromFrame(response).messageType() == StreamInit.MessageType.ACCEPT) {
                streams.put(request.streamType(), stream);
                inputs.put(request.streamType(), reader);
            }
        }
        boolean accepted = StreamInit.decodeFromFrame(response).messageType() == StreamInit.MessageType.ACCEPT;
        try {
            FrameStreams.writeFrameAndFlush(stream.getOutputStream(), response, limits);
        } catch (IOException | RuntimeException e) {
            if (accepted) {
                // The manager already marked the fifth context OPEN/READY before the ACCEPT
                // bytes were written. If writing that ACCEPT fails, merely closing this one
                // context would leave the group permanently READY-but-not-all-open with no
                // readyFuture completion. Close the whole connection/group so cleanup releases
                // its map entry, stream slots and backend.
                close(PROTOCOL_ERROR, "failed to write StreamInit ACCEPT");
            } else {
                abortStreamQuietly(stream);
            }
            return;
        }
        if (!accepted) {
            // Send HANDSHAKE REJECT followed by a graceful FIN. Do NOT reset the send
            // direction here: Kwik reset() discards queued output, which can race away the
            // structured REJECT before the peer reads it. Only malformed/unanswerable
            // streams use resetStream directly.
            closeRejectedStream(stream);
            return;
        }
        synchronized (lock) {
            if (!closed.get() && manager.isReady()) {
                ready.complete(null);
            }
        }
    }

    /** Closes the whole group/connection. Idempotent; Kwik aborts all member streams. */
    @Override
    public void close() {
        close(0L, "server stream group closed");
    }

    public void close(long applicationErrorCode, String reason) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        synchronized (lock) {
            if (manager != null) {
                manager.close();
            }
        }
        if (!ready.isDone()) {
            ready.completeExceptionally(new IOException("Stream group closed before becoming READY"));
        }
        try {
            connection.close(applicationErrorCode, reason);
        } catch (RuntimeException ignored) {
            // Best effort; the group is closed regardless.
        }
    }

    public static void abortStream(QuicStream stream) {
        abortStream(stream, PROTOCOL_ERROR);
    }

    public static void abortStream(QuicStream stream, long applicationErrorCode) {
        try {
            stream.abortReading(applicationErrorCode);
        } catch (RuntimeException ignored) {
        }
        try {
            stream.resetStream(applicationErrorCode);
        } catch (RuntimeException ignored) {
        }
    }

    private static void abortStreamQuietly(QuicStream stream) {
        abortStream(stream);
    }

    private static void closeRejectedStream(QuicStream stream) {
        try {
            stream.getOutputStream().close();
        } catch (IOException | RuntimeException ignored) {
        }
        try {
            stream.abortReading(PROTOCOL_ERROR);
        } catch (RuntimeException ignored) {
        }
    }
}
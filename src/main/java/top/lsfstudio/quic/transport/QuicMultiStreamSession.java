package top.lsfstudio.quic.transport;

import tech.kwik.core.QuicClientConnection;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;
import top.lsfstudio.quic.stream.FrameStreams;
import top.lsfstudio.quic.stream.LsfStreamManager;
import top.lsfstudio.quic.stream.LsfStreamRouter;

import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A Phase 2D client session: one QUIC connection whose five logical streams have
 * completed the explicit StreamInit handshake (each has an independent Frame reader
 * and per-stream sequence). Closing the session closes the QUIC connection; falling
 * back to TCP after this point is never allowed.
 */
public final class QuicMultiStreamSession implements AutoCloseable {
    private final QuicClientConnection connection;
    private final EnumMap<StreamType, QuicStream> streams;
    private final EnumMap<StreamType, FrameInputStream> inputs;
    private final LsfStreamManager streamManager;
    private final LsfStreamRouter streamRouter;
    private final ProtocolLimits limits;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    QuicMultiStreamSession(QuicClientConnection connection,
                           EnumMap<StreamType, QuicStream> streams,
                           EnumMap<StreamType, FrameInputStream> inputs,
                           LsfStreamManager streamManager,
                           ProtocolLimits limits) {
        this.connection = Objects.requireNonNull(connection, "connection");
        this.streams = new EnumMap<>(streams);
        this.inputs = new EnumMap<>(inputs);
        this.streamManager = Objects.requireNonNull(streamManager, "streamManager");
        this.limits = Objects.requireNonNull(limits, "limits");
        if (this.streams.size() != StreamType.values().length || this.inputs.size() != StreamType.values().length) {
            throw new IllegalArgumentException("exactly five streams and readers are required");
        }
        this.streamRouter = new LsfStreamRouter(streamManager);
    }

    public QuicClientConnection connection() {
        return connection;
    }

    public QuicConnection quicConnection() {
        return connection;
    }

    public LsfStreamManager manager() {
        return streamManager;
    }

    public LsfStreamRouter router() {
        return streamRouter;
    }

    public ProtocolLimits limits() {
        return limits;
    }

    /** The QUIC stream explicitly bound to the given logical StreamType. */
    public QuicStream stream(StreamType type) {
        return streams.get(Objects.requireNonNull(type, "type"));
    }

    public int streamId(StreamType type) {
        return stream(type).getStreamId();
    }

    /** Shared blocking reader for a logical stream; retains handshake-read-ahead bytes. */
    public FrameInputStream input(StreamType type) {
        return inputs.get(Objects.requireNonNull(type, "type"));
    }

    public Map<StreamType, QuicStream> streams() {
        return Collections.unmodifiableMap(streams);
    }

    public Map<StreamType, Integer> streamIds() {
        EnumMap<StreamType, Integer> ids = new EnumMap<>(StreamType.class);
        for (Map.Entry<StreamType, QuicStream> entry : streams.entrySet()) {
            ids.put(entry.getKey(), entry.getValue().getStreamId());
        }
        return Collections.unmodifiableMap(ids);
    }

    public void writeFrame(Frame frame) throws IOException {
        Objects.requireNonNull(frame, "frame");
        if (closed.get()) {
            throw new IOException("Multi-stream session is closed");
        }
        QuicStream target = streams.get(frame.streamType());
        FrameStreams.writeFrame(target.getOutputStream(), frame, limits);
        target.getOutputStream().flush();
    }

    /** True while Kwik's client state is Connected and this session was not closed locally. */
    public boolean isOpen() {
        return !closed.get() && connection.isConnected();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            streamManager.close();
            connection.close();
        }
    }

    /** Closes the connection with an application error; manager contexts become CLOSED. */
    public void close(long applicationErrorCode, String reason) {
        if (closed.compareAndSet(false, true)) {
            streamManager.close();
            connection.close(applicationErrorCode, reason);
        }
    }

    public void closeGracefully(Duration maxWait) {
        Objects.requireNonNull(maxWait, "maxWait");
        if (closed.compareAndSet(false, true)) {
            streamManager.close();
            connection.closeAndWait(maxWait);
        }
    }

    @Override
    public String toString() {
        return "QuicMultiStreamSession[streamIds=" + streamIds() + ", ready=" + streamManager.isReady() + ", open=" + isOpen() + ']';
    }
}

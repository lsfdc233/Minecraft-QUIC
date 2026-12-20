package top.lsfstudio.quic.transport;

import tech.kwik.core.QuicClientConnection;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;

import java.time.Duration;
import java.util.Objects;

/**
 * The result of a successful {@link QuicClientTransport#connect}: an established raw
 * QUIC connection plus the client-initiated bidirectional stream created for it.
 *
 * <p>The stream is a reliable byte stream without message boundaries. Closing this
 * session closes the underlying QUIC connection; closing the stream's output half
 * alone only sends FIN for that direction.</p>
 */
public final class QuicClientSession implements AutoCloseable {

    private final QuicClientConnection connection;
    private final QuicStream stream;

    public QuicClientSession(QuicClientConnection connection, QuicStream stream) {
        this.connection = Objects.requireNonNull(connection, "connection");
        this.stream = Objects.requireNonNull(stream, "stream");
    }

    /** The connected Kwik client connection. */
    public QuicClientConnection connection() {
        return connection;
    }

    /** The same connection typed as the base Kwik connection interface. */
    public QuicConnection quicConnection() {
        return connection;
    }

    /** The already-created client-initiated bidirectional stream. */
    public QuicStream stream() {
        return stream;
    }

    public int streamId() {
        return stream.getStreamId();
    }

    /** True while Kwik's client state is Connected. */
    public boolean isOpen() {
        return connection.isConnected();
    }

    /** Immediately closes the QUIC connection with NO_ERROR (non-blocking). */
    @Override
    public void close() {
        connection.close();
    }

    /**
     * Closes the connection and waits for close to complete, capped by Kwik at
     * min(maxWait, 4 * PTO). Intended for shutdown paths, not hot error paths.
     */
    public void closeGracefully(Duration maxWait) {
        connection.closeAndWait(Objects.requireNonNull(maxWait, "maxWait"));
    }

    /** Closes with an application error code and reason. */
    public void close(long applicationErrorCode, String reason) {
        connection.close(applicationErrorCode, reason);
    }

    @Override
    public String toString() {
        return "QuicClientSession[streamId=" + stream.getStreamId() + ", open=" + isOpen() + "]";
    }
}

package top.lsfstudio.quic.transport;

import tech.kwik.core.ConnectionListener;
import tech.kwik.core.ConnectionTerminatedEvent;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import tech.kwik.core.log.NullLogger;
import tech.kwik.core.server.ApplicationProtocolConnection;
import tech.kwik.core.server.ApplicationProtocolConnectionFactory;
import tech.kwik.core.server.ServerConnectionConfig;
import tech.kwik.core.server.ServerConnector;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Server-side raw QUIC transport built on Kwik's {@link ServerConnector}.
 *
 * <p>The transport binds one UDP socket (port 0 selects an ephemeral port and the
 * actual port is available from {@link #port()}), registers the ALPN, configures
 * both the connection configuration and the ALPN factory's stream limits, and
 * accepts client-initiated bidirectional streams. A stream is only accepted when
 * {@code isBidirectional() && isClientInitiatedBidirectional()}; otherwise both
 * directions are aborted with application error code
 * {@value #APPLICATION_ERROR_INVALID_STREAM_DIRECTION}.</p>
 *
 * <p>Accepted streams are handed to the injected {@link Executor} and then to the
 * injected {@link Consumer Consumer&lt;QuicStream&gt;}. Kwik's single-thread callback
 * is never blocked by application IO.</p>
 */
public final class QuicServerTransport implements AutoCloseable {

    /** Default ALPN; must match the client options / LsfQuic.ALPN. */
    public static final String DEFAULT_ALPN = "lsf-quic/1";

    /**
     * Phase 2D connection-aware stream handler. All callbacks for streams of one
     * QUIC connection receive the same {@code QuicConnection} object from
     * {@code ApplicationProtocolConnectionFactory.createConnection}; streamId is
     * only unique inside one connection and must never be used as a global key.
     */
    @FunctionalInterface
    public interface ConnectionStreamHandler {
        void accept(QuicConnection connection, QuicStream stream);

        /**
         * Called once on Kwik's per-connection callback thread when the QUIC connection
         * terminates. Implementations must be non-blocking (schedule cleanup on their
         * own executor). Default no-op preserves lambda handlers.
         */
        default void onConnectionClosed(QuicConnection connection) {
        }
    }

    public static final int DEFAULT_MAX_BIDIRECTIONAL_STREAMS = 16;
    public static final long DEFAULT_MAX_TOTAL_BIDIRECTIONAL_STREAMS = 64;
    public static final long DEFAULT_MAX_BIDIRECTIONAL_STREAM_BUFFER_SIZE = 1_000_000L;
    public static final long DEFAULT_MAX_UNIDIRECTIONAL_STREAM_BUFFER_SIZE = 65_536L;
    public static final long DEFAULT_MAX_CONNECTION_BUFFER_SIZE = 4_000_000L;
    public static final Duration DEFAULT_HANDSHAKE_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofSeconds(30);

    /** Application error code used when a peer opens a stream with the wrong direction. */
    public static final long APPLICATION_ERROR_INVALID_STREAM_DIRECTION = 0x51L;
    /** Application error code used when the injected stream handler fails or the executor rejects it. */
    public static final long APPLICATION_ERROR_STREAM_HANDLER_FAILED = 0x52L;

    private static final String KEYSTORE_PASSWORD = "lsf-quic-transport-in-memory-keystore";

    private final ServerConnector connector;
    private final InetSocketAddress localAddress;
    private final String alpn;
    private final CertificatePin certificatePin;
    private final Executor executor;
    private final Consumer<QuicStream> streamHandler;
    private final int maxBidirectionalStreams;
    private final long maxTotalBidirectionalStreams;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private QuicServerTransport(ServerConnector connector, InetSocketAddress localAddress, String alpn,
                                CertificatePin certificatePin, Executor executor,
                                Consumer<QuicStream> streamHandler, int maxBidirectionalStreams,
                                long maxTotalBidirectionalStreams) {
        this.connector = connector;
        this.localAddress = localAddress;
        this.alpn = alpn;
        this.certificatePin = certificatePin;
        this.executor = executor;
        this.streamHandler = streamHandler;
        this.maxBidirectionalStreams = maxBidirectionalStreams;
        this.maxTotalBidirectionalStreams = maxTotalBidirectionalStreams;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Actual UDP port the transport is bound to (useful when port 0 was requested). */
    public int port() {
        return localAddress.getPort();
    }

    /** The bound UDP socket address. */
    public InetSocketAddress localAddress() {
        return localAddress;
    }

    public String alpn() {
        return alpn;
    }

    /** SHA-256 pin of the exact certificate this server presents. */
    public CertificatePin certificatePin() {
        return certificatePin;
    }

    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Stops accepting new connections and closes all active connections (via Kwik's
     * {@link ServerConnector#close()}), then releases the UDP socket. Idempotent.
     */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            connector.close();
        }
    }

    /**
     * Entries from Kwik's peer-initiated-stream callback. Must remain non-blocking.
     * Only the dispatcher work is done here; the handler runs on the injected executor.
     */
    private void acceptPeerInitiatedStream(Consumer<QuicStream> handler, QuicStream stream) {
        if (closed.get() || !stream.isBidirectional() || !stream.isClientInitiatedBidirectional()) {
            rejectStream(stream, closed.get()
                    ? APPLICATION_ERROR_STREAM_HANDLER_FAILED
                    : APPLICATION_ERROR_INVALID_STREAM_DIRECTION);
            return;
        }
        try {
            executor.execute(() -> runHandler(handler, stream));
        } catch (RuntimeException rejected) {
            rejectStream(stream, APPLICATION_ERROR_STREAM_HANDLER_FAILED);
        }
    }

    private void runHandler(Consumer<QuicStream> handler, QuicStream stream) {
        try {
            handler.accept(stream);
        } catch (Throwable failure) {
            // The consumer contract is an ownership transfer of the stream; if it fails,
            // make sure the peer observes an error rather than a dangling stream.
            rejectStream(stream, APPLICATION_ERROR_STREAM_HANDLER_FAILED);
        }
    }

    /** Connection-aware variant used by Phase 2D; dispatch stays off Kwik's callback thread. */
    private void acceptPeerInitiatedStream(ConnectionStreamHandler handler, QuicConnection owner, QuicStream stream) {
        if (closed.get() || !stream.isBidirectional() || !stream.isClientInitiatedBidirectional()) {
            rejectStream(stream, closed.get()
                    ? APPLICATION_ERROR_STREAM_HANDLER_FAILED
                    : APPLICATION_ERROR_INVALID_STREAM_DIRECTION);
            return;
        }
        try {
            executor.execute(() -> runHandler(handler, owner, stream));
        } catch (RuntimeException rejected) {
            rejectStream(stream, APPLICATION_ERROR_STREAM_HANDLER_FAILED);
        }
    }

    private void runHandler(ConnectionStreamHandler handler, QuicConnection owner, QuicStream stream) {
        try {
            handler.accept(owner, stream);
        } catch (Throwable failure) {
            rejectStream(stream, APPLICATION_ERROR_STREAM_HANDLER_FAILED);
        }
    }

    private static void rejectStream(QuicStream stream, long applicationErrorCode) {
        try {
            stream.abortReading(applicationErrorCode);
        } catch (RuntimeException ignored) {
            // Best effort: the connection may already have been closed.
        }
        try {
            stream.resetStream(applicationErrorCode);
        } catch (RuntimeException ignored) {
            // Unidirectional receive-only streams have a no-op output side; ignore other races too.
        }
    }

    private final class Acceptor implements ApplicationProtocolConnectionFactory {
        private final Consumer<QuicStream> legacyHandler;
        private final ConnectionStreamHandler connectionHandler;

        private Acceptor(Consumer<QuicStream> legacyHandler, ConnectionStreamHandler connectionHandler) {
            if ((legacyHandler == null) == (connectionHandler == null)) {
                throw new IllegalArgumentException("Exactly one stream handler must be set");
            }
            this.legacyHandler = legacyHandler;
            this.connectionHandler = connectionHandler;
        }

        @Override
        public int maxConcurrentPeerInitiatedBidirectionalStreams() {
            return maxBidirectionalStreams;
        }

        @Override
        public long maxTotalPeerInitiatedBidirectionalStreams() {
            return maxTotalBidirectionalStreams;
        }

        @Override
        public int maxConcurrentPeerInitiatedUnidirectionalStreams() {
            return 0;
        }

        @Override
        public long maxTotalPeerInitiatedUnidirectionalStreams() {
            return 0L;
        }

        @Override
        public ApplicationProtocolConnection createConnection(String protocol, QuicConnection connection) {
            final QuicConnection owner = Objects.requireNonNull(connection, "connection");
            if (connectionHandler != null) {
                owner.setConnectionListener(new ConnectionListener() {
                    @Override
                    public void disconnected(ConnectionTerminatedEvent event) {
                        try {
                            connectionHandler.onConnectionClosed(owner);
                        } catch (RuntimeException ignored) {
                            // Listener callback must never fail the Kwik event thread.
                        }
                    }
                });
                return new ApplicationProtocolConnection() {
                    @Override
                    public void acceptPeerInitiatedStream(QuicStream stream) {
                        QuicServerTransport.this.acceptPeerInitiatedStream(connectionHandler, owner, stream);
                    }
                };
            }
            return new ApplicationProtocolConnection() {
                @Override
                public void acceptPeerInitiatedStream(QuicStream stream) {
                    QuicServerTransport.this.acceptPeerInitiatedStream(legacyHandler, stream);
                }
            };
        }
    }

    /** Builder for {@link QuicServerTransport}. */
    public static final class Builder {
        private int port = -1;
        private InetAddress bindAddress;
        private String alpn = DEFAULT_ALPN;
        private final List<AdditionalProtocol> additionalProtocols = new ArrayList<>();
        private QuicTls.KeyMaterial keyMaterial;
        private Executor executor;
        private Consumer<QuicStream> streamHandler;
        private int maxBidirectionalStreams = DEFAULT_MAX_BIDIRECTIONAL_STREAMS;
        private long maxTotalBidirectionalStreams = DEFAULT_MAX_TOTAL_BIDIRECTIONAL_STREAMS;
        private long maxBidirectionalStreamBufferSize = DEFAULT_MAX_BIDIRECTIONAL_STREAM_BUFFER_SIZE;
        private long maxUnidirectionalStreamBufferSize = DEFAULT_MAX_UNIDIRECTIONAL_STREAM_BUFFER_SIZE;
        private long maxConnectionBufferSize = DEFAULT_MAX_CONNECTION_BUFFER_SIZE;
        private Duration handshakeTimeout = DEFAULT_HANDSHAKE_TIMEOUT;
        private Duration idleTimeout = DEFAULT_IDLE_TIMEOUT;

        private Builder() {
        }

        /** UDP port to bind; 0 requests an ephemeral port. Mandatory. */
        public Builder port(int port) {
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException("Port must be in 0..65535, got " + port);
            }
            this.port = port;
            return this;
        }

        /** Local address to bind; when omitted Java's wildcard address is used. */
        public Builder bindAddress(InetAddress bindAddress) {
            this.bindAddress = bindAddress;
            return this;
        }

        public Builder alpn(String alpn) {
            this.alpn = Objects.requireNonNull(alpn, "alpn");
            return this;
        }

        /**
         * Registers one more ALPN on the same UDP endpoint, with its own stream handler.
         * This is how the Phase 2C Packet-aware transport (lsf-quic/2) coexists with the
         * Phase 1 raw tunnel (lsf-quic/1) on the Minecraft server port.
         */
        public Builder additionalProtocol(String alpn, Consumer<QuicStream> streamHandler) {
            Objects.requireNonNull(alpn, "alpn");
            Objects.requireNonNull(streamHandler, "streamHandler");
            this.additionalProtocols.add(new AdditionalProtocol(alpn, streamHandler, null));
            return this;
        }

        /**
         * Registers an ALPN whose handler needs the owning QUIC connection (Phase 2D
         * multi-stream grouping). Kwik invokes createConnection once per QUIC connection;
         * every stream accepted for that connection is dispatched with the same owner object.
         */
        public Builder additionalProtocol(String alpn, ConnectionStreamHandler streamHandler) {
            Objects.requireNonNull(alpn, "alpn");
            Objects.requireNonNull(streamHandler, "streamHandler");
            this.additionalProtocols.add(new AdditionalProtocol(alpn, null, streamHandler));
            return this;
        }

        private record AdditionalProtocol(String alpn, Consumer<QuicStream> streamHandler,
                                           ConnectionStreamHandler connectionStreamHandler) {
        }

        public Builder keyMaterial(QuicTls.KeyMaterial keyMaterial) {
            this.keyMaterial = Objects.requireNonNull(keyMaterial, "keyMaterial");
            return this;
        }

        /** Executor that runs stream handlers; must not execute inline on Kwik's callback thread. */
        public Builder executor(Executor executor) {
            this.executor = Objects.requireNonNull(executor, "executor");
            return this;
        }

        /** Consumer that takes ownership of each accepted bidirectional stream. */
        public Builder streamHandler(Consumer<QuicStream> streamHandler) {
            this.streamHandler = Objects.requireNonNull(streamHandler, "streamHandler");
            return this;
        }

        public Builder maxBidirectionalStreams(int max) {
            this.maxBidirectionalStreams = max;
            return this;
        }

        public Builder maxTotalBidirectionalStreams(long max) {
            this.maxTotalBidirectionalStreams = max;
            return this;
        }

        public Builder maxBidirectionalStreamBufferSize(long size) {
            this.maxBidirectionalStreamBufferSize = size;
            return this;
        }

        public Builder maxUnidirectionalStreamBufferSize(long size) {
            this.maxUnidirectionalStreamBufferSize = size;
            return this;
        }

        public Builder maxConnectionBufferSize(long size) {
            this.maxConnectionBufferSize = size;
            return this;
        }

        public Builder handshakeTimeout(Duration timeout) {
            this.handshakeTimeout = Objects.requireNonNull(timeout, "handshakeTimeout");
            return this;
        }

        public Builder idleTimeout(Duration timeout) {
            this.idleTimeout = Objects.requireNonNull(timeout, "idleTimeout");
            return this;
        }

        /**
         * Binds the UDP socket, builds and starts the Kwik connector.
         *
         * @throws IOException if binding, keystore creation or connector startup fails
         * @throws IllegalStateException if mandatory builder fields were not set
         */
        public QuicServerTransport start() throws IOException {
            validate();

            char[] keystorePassword = KEYSTORE_PASSWORD.toCharArray();
            DatagramSocket socket = null;
            ServerConnector connector = null;
            try {
                socket = new DatagramSocket(null);
                socket.setReuseAddress(false);
                socket.bind(new InetSocketAddress(bindAddress, port));
                InetSocketAddress bound = (InetSocketAddress) socket.getLocalSocketAddress();

                KeyStore keyStore = QuicTls.inMemoryKeyStore(keyMaterial, QuicTls.DEFAULT_KEY_ALIAS, keystorePassword);
                ServerConnectionConfig config = ServerConnectionConfig.builder()
                        .maxIdleTimeout((int) idleTimeout.toMillis())
                        .maxConnectionBufferSize(maxConnectionBufferSize)
                        .maxBidirectionalStreamBufferSize(maxBidirectionalStreamBufferSize)
                        .maxUnidirectionalStreamBufferSize(maxUnidirectionalStreamBufferSize)
                        .maxOpenPeerInitiatedBidirectionalStreams(maxBidirectionalStreams)
                        .maxOpenPeerInitiatedUnidirectionalStreams(0)
                        .maxTotalPeerInitiatedBidirectionalStreams(maxTotalBidirectionalStreams)
                        .maxTotalPeerInitiatedUnidirectionalStreams(0)
                        .retryRequired(false)
                        .connectionIdLength(8)
                        .build();

                connector = ServerConnector.builder()
                        .withSocket(socket)
                        .withKeyStore(keyStore, QuicTls.DEFAULT_KEY_ALIAS, keystorePassword)
                        .withConfiguration(config)
                        .withHandshakeTimeout(handshakeTimeout)
                        .withLogger(new NullLogger())
                        .build();

                CertificatePin pin = CertificatePin.of(keyMaterial.certificate());
                QuicServerTransport transport = new QuicServerTransport(connector, bound, alpn, pin,
                        executor, streamHandler, maxBidirectionalStreams, maxTotalBidirectionalStreams);
                connector.registerApplicationProtocol(alpn, transport.new Acceptor(streamHandler, null));
                for (AdditionalProtocol extra : additionalProtocols) {
                    Acceptor acceptor = extra.connectionStreamHandler() != null
                            ? transport.new Acceptor(null, extra.connectionStreamHandler())
                            : transport.new Acceptor(extra.streamHandler(), null);
                    connector.registerApplicationProtocol(extra.alpn(), acceptor);
                }
                connector.start();
                return transport;
            } catch (GeneralSecurityException e) {
                cleanup(connector, socket);
                throw new IOException("Cannot initialise QUIC server TLS identity", e);
            } catch (IOException | RuntimeException e) {
                cleanup(connector, socket);
                throw e;
            }
        }

        private void validate() {
            if (port < 0) {
                throw new IllegalStateException("port(int) must be set (use 0 for an ephemeral port)");
            }
            if (keyMaterial == null) {
                throw new IllegalStateException("keyMaterial(QuicTls.KeyMaterial) must be set");
            }
            if (executor == null) {
                throw new IllegalStateException("executor(Executor) must be set");
            }
            if (streamHandler == null) {
                throw new IllegalStateException("streamHandler(Consumer<QuicStream>) must be set");
            }
            if (alpn == null || alpn.isBlank()) {
                throw new IllegalArgumentException("ALPN must not be blank");
            }
            Set<String> knownAlpns = new HashSet<>();
            knownAlpns.add(alpn);
            for (AdditionalProtocol extra : additionalProtocols) {
                if (extra.alpn().isBlank()) {
                    throw new IllegalArgumentException("Additional ALPN must not be blank");
                }
                if (!knownAlpns.add(extra.alpn())) {
                    throw new IllegalArgumentException("Duplicate ALPN registration: " + extra.alpn());
                }
            }
            if (maxBidirectionalStreams < 1) {
                throw new IllegalArgumentException("maxBidirectionalStreams must be >= 1");
            }
            if (maxTotalBidirectionalStreams < maxBidirectionalStreams) {
                throw new IllegalArgumentException("maxTotalBidirectionalStreams must be >= maxBidirectionalStreams");
            }
            if (maxBidirectionalStreamBufferSize <= 0 || maxUnidirectionalStreamBufferSize <= 0) {
                throw new IllegalArgumentException("Stream buffer sizes must be positive");
            }
            if (maxConnectionBufferSize < Math.max(maxBidirectionalStreamBufferSize, maxUnidirectionalStreamBufferSize)) {
                throw new IllegalArgumentException(
                        "maxConnectionBufferSize must be >= the largest stream buffer size");
            }
            if (handshakeTimeout.isZero() || handshakeTimeout.isNegative()) {
                throw new IllegalArgumentException("handshakeTimeout must be positive");
            }
            long idleMillis = idleTimeout.toMillis();
            if (idleMillis < 1 || idleMillis > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("idleTimeout must be between 1 ms and Integer.MAX_VALUE ms");
            }
        }

        private static void cleanup(ServerConnector connector, DatagramSocket socket) {
            if (connector != null) {
                try {
                    connector.close();
                } catch (RuntimeException ignored) {
                    // Startup failed; best-effort cleanup.
                }
            } else if (socket != null) {
                try {
                    socket.close();
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup.
                }
            }
        }
    }
}
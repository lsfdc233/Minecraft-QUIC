package top.lsfstudio.quic.transport;

import tech.kwik.core.QuicClientConnection;
import tech.kwik.core.QuicStream;

import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamInit;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.FrameInputStream;
import top.lsfstudio.quic.stream.FrameStreams;
import top.lsfstudio.quic.stream.LsfStreamManager;

import java.io.IOException;
import java.net.ConnectException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Static entry point for opening one authenticated raw-QUIC session.
 *
 * <p>The explicitly configured leaf-certificate SHA-256 fingerprint is the server
 * identity. This class always installs a {@link PinnedTrustManager} (fingerprint +
 * certificate validity) and never calls {@code noServerCertificateCheck()}. Because
 * the server's self-signed certificate has only localhost SANs while clients may
 * connect through any configured public hostname or IP, this class also calls
 * {@code noServerHostnameVerification()}: DNS/CN matching is intentionally not part
 * of the pinned-identity policy. A pin failure is reported as
 * {@link QuicSecurityException} with {@code fallbackAllowed() == false}; ordinary
 * handshake unavailability is reported as {@link QuicUnavailableException} with
 * {@code fallbackAllowed() == true}. Phase 4E adds overloads taking an immutable
 * {@link PinRotationPolicy} (current pin plus an optional previous pin accepted only
 * strictly before its configured expiry); the legacy {@link CertificatePin} overloads
 * delegate to a current-only policy and keep their behaviour unchanged.</p>
 */
public final class QuicClientTransport {

    private QuicClientTransport() {
    }

    /** Connects with default options and creates the initial bidirectional stream. */
    public static QuicClientSession connect(String host, int port, CertificatePin pin)
            throws QuicTransportException {
        return connect(host, port, pin, QuicClientOptions.defaults());
    }

    /** Connects with explicit options and creates the initial bidirectional stream. */
    public static QuicClientSession connect(String host, int port, CertificatePin pin, QuicClientOptions options)
            throws QuicTransportException {
        Objects.requireNonNull(pin, "pin");
        return connect(host, port, PinRotationPolicy.currentOnly(pin), options);
    }

    /**
     * Phase 4E: connects using a current pin plus an optional time-bounded previous pin,
     * then creates the initial bidirectional stream. Identity is still the explicit
     * SHA-256 pin policy; no certificate from the network can add or extend a pin.
     */
    public static QuicClientSession connect(String host, int port, PinRotationPolicy policy, QuicClientOptions options)
            throws QuicTransportException {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(options, "options");
        String targetHost = requireHost(host);
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Port must be in 1..65535, got " + port);
        }
        if (!policy.appliesTo(targetHost, port)) {
            throw new QuicSecurityException(SecurityFailureReason.PIN_SCOPE_MISMATCH,
                    scopeMismatchMessage(policy, targetHost, port));
        }

        PinnedTrustManager trustManager = new PinnedTrustManager(policy);
        QuicClientConnection connection = null;
        try {
            connection = openConnection(targetHost, port, options, trustManager);
            QuicStream stream = connection.createStream(true);
            return new QuicClientSession(connection, stream);
        } catch (IOException e) {
            closeQuietly(connection);
            throw classifyFailure(targetHost, port, e, trustManager);
        } catch (RuntimeException e) {
            closeQuietly(connection);
            throw e;
        }
    }

    private static QuicClientConnection openConnection(String targetHost, int port, QuicClientOptions options,
                                                         PinnedTrustManager trustManager) throws IOException {
        QuicClientConnection.Builder builder = QuicClientConnection.newBuilder()
                .host(targetHost)
                .port(port)
                .applicationProtocol(options.alpn())
                .connectTimeout(options.connectTimeout())
                .maxIdleTimeout(options.idleTimeout())
                .maxOpenPeerInitiatedBidirectionalStreams(options.maxPeerInitiatedBidirectionalStreams())
                .maxOpenPeerInitiatedUnidirectionalStreams(options.maxPeerInitiatedUnidirectionalStreams())
                .customTrustManager(trustManager)
                // Identity is the explicitly configured certificate pin (方案.md §13.1 allowed).
                // Do NOT disable certificate checking; only DNS/CN matching is not applicable.
                .noServerHostnameVerification();
        if (options.preferIpv4()) {
            builder = builder.preferIPv4();
        }
        QuicClientConnection connection = builder.build();
        connection.connect();
        return connection;
    }

    private static final SecureRandom NONCE_RANDOM = new SecureRandom();

    /**
     * Phase 2D: opens a QUIC connection with the caller-selected multi-stream ALPN and
     * explicitly initializes all five client-initiated bidirectional streams before
     * returning. Every stream gets a StreamInit REQUEST using the same 16-byte
     * connection nonce and must receive a matching ACCEPT (sequence 1 in the server
     * direction) before the session is returned. No Minecraft Login byte can be sent
     * before this method returns.
     *
     * <p>{@code options.alpn()} must be {@link QuicProtocol#ALPN_MULTI_STREAM_V2}. The
     * ordinary single-stream connect path above is unchanged.</p>
     */
    public static QuicMultiStreamSession connectMultiStream(String host, int port, CertificatePin pin,
                                                             QuicClientOptions options, ProtocolLimits limits,
                                                             Duration initTimeout) throws QuicTransportException {
        Objects.requireNonNull(pin, "pin");
        return connectMultiStream(host, port, PinRotationPolicy.currentOnly(pin), options, limits, initTimeout);
    }

    /**
     * Phase 4E multi-stream variant: the same rotation policy semantics as
     * {@link #connect(String, int, PinRotationPolicy, QuicClientOptions)} apply before any
     * stream is initialized.
     */
    public static QuicMultiStreamSession connectMultiStream(String host, int port, PinRotationPolicy policy,
                                                             QuicClientOptions options, ProtocolLimits limits,
                                                             Duration initTimeout) throws QuicTransportException {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(initTimeout, "initTimeout");
        if (initTimeout.isZero() || initTimeout.isNegative()) {
            throw new IllegalArgumentException("initTimeout must be positive");
        }
        if (!QuicProtocol.ALPN_MULTI_STREAM_V2.equals(options.alpn())) {
            throw new IllegalArgumentException("connectMultiStream requires ALPN " + QuicProtocol.ALPN_MULTI_STREAM_V2);
        }
        String targetHost = requireHost(host);
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Port must be in 1..65535, got " + port);
        }
        if (!policy.appliesTo(targetHost, port)) {
            throw new QuicSecurityException(SecurityFailureReason.PIN_SCOPE_MISMATCH,
                    scopeMismatchMessage(policy, targetHost, port));
        }

        PinnedTrustManager trustManager = new PinnedTrustManager(policy);
        QuicClientConnection connection = null;
        ExecutorService initExecutor = null;
        try {
            connection = openConnection(targetHost, port, options, trustManager);
            final QuicClientConnection connected = connection;
            initExecutor = Executors.newSingleThreadExecutor(r ->
                    Thread.ofVirtual().name("lsf-quic-multi-init").unstarted(r));
            Future<QuicMultiStreamSession> initialization =
                    initExecutor.submit(() -> initializeMultiStream(connected, limits));
            try {
                return initialization.get(initTimeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                closeQuietly(connection);
                initialization.cancel(true);
                throw new QuicUnavailableException(TransportFailureKind.QUIC_TIMEOUT,
                        "Phase 2D StreamInit on " + targetHost + ":" + port
                                + " timed out after " + initTimeout.toMillis() + " ms", timeout);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                closeQuietly(connection);
                initialization.cancel(true);
                throw new QuicUnavailableException("Interrupted while initializing multi-stream session to "
                        + targetHost + ":" + port, interrupted);
            } catch (ExecutionException failed) {
                closeQuietly(connection);
                Throwable cause = failed.getCause();
                if (cause instanceof QuicTransportException qte) {
                    throw qte;
                }
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw new QuicUnavailableException(TransportFailureKind.PROTOCOL_INCOMPATIBLE,
                        "Phase 2D multi-stream initialization failed on "
                                + targetHost + ":" + port + ": " + cause, cause);
            }
        } catch (QuicTransportException e) {
            closeQuietly(connection);
            throw e;
        } catch (IOException e) {
            closeQuietly(connection);
            throw classifyFailure(targetHost, port, e, trustManager);
        } catch (RuntimeException e) {
            closeQuietly(connection);
            throw e;
        } finally {
            if (initExecutor != null) {
                initExecutor.shutdownNow();
            }
        }
    }

    private static QuicMultiStreamSession initializeMultiStream(QuicClientConnection connection, ProtocolLimits limits)
            throws IOException {
        byte[] nonce = new byte[StreamInit.NONCE_SIZE];
        NONCE_RANDOM.nextBytes(nonce);
        LsfStreamManager manager = new LsfStreamManager(LsfStreamManager.Role.CLIENT, nonce, limits);
        EnumMap<StreamType, QuicStream> streams = new EnumMap<>(StreamType.class);
        EnumMap<StreamType, FrameInputStream> inputs = new EnumMap<>(StreamType.class);
        try {
            for (StreamType type : StreamType.values()) {
                // Serial creation keeps stream IDs deterministic (0,4,8,12,16) only for diagnostics;
                // binding is the explicit StreamInit below, never the numeric ID.
                QuicStream stream = connection.createStream(true);
                streams.put(type, stream);
                FrameInputStream reader = new FrameInputStream(stream.getInputStream(), limits);
                inputs.put(type, reader);
                Frame request = manager.beginClientStream(type);
                FrameStreams.writeFrameAndFlush(stream.getOutputStream(), request, limits);
                Frame response = reader.readRequired();
                if (response.frameType() != top.lsfstudio.quic.protocol.v2.FrameType.HANDSHAKE) {
                    throw new IOException("Expected StreamInit HANDSHAKE response on " + type
                            + ", got " + response.frameType());
                }
                boolean accepted = manager.acceptServerResponse(type, response);
                if (!accepted) {
                    throw new IOException("Server rejected StreamInit for " + type + ": "
                            + StreamInit.decodeFromFrame(response).status());
                }
            }
            if (!manager.isReady()) {
                throw new IOException("Stream manager is not READY after five accepts");
            }
            return new QuicMultiStreamSession(connection, streams, inputs, manager, limits);
        } catch (IOException | RuntimeException e) {
            manager.close();
            throw e;
        }
    }

    /**
     * Legacy convenience overload that parses a single current pin with {@link CertificatePin#parse(String)}.
     * It does not understand the Phase 4E {@code ;previous_until=...} rotation suffix; use
     * {@link #connect(String, int, PinRotationPolicy, QuicClientOptions)} or the client config path
     * (which resolves {@link TrustedPinEntry} entries) for rotation.
     */
    public static QuicClientSession connect(String host, int port, String pinSpec)
            throws QuicTransportException {
        return connect(host, port, pinSpec, QuicClientOptions.defaults());
    }

    /**
     * Legacy convenience overload that parses a single current pin with {@link CertificatePin#parse(String)};
     * it does not accept {@code ;previous_until=...}. Use the {@link PinRotationPolicy} overload for rotation.
     */
    public static QuicClientSession connect(String host, int port, String pinSpec, QuicClientOptions options)
            throws QuicTransportException {
        Objects.requireNonNull(pinSpec, "pinSpec");
        return connect(host, port, CertificatePin.parse(pinSpec), options);
    }

    private static QuicTransportException classifyFailure(String host, int port, IOException failure,
                                                           PinnedTrustManager trustManager) {
        PinnedTrustManager.Rejection rejection = trustManager.lastRejection();
        String endpoint = host + ":" + port;
        if (rejection != null) {
            return new QuicSecurityException(rejection.reason(),
                    "QUIC server certificate rejected for " + endpoint + " ("
                            + rejection.reason() + "): " + rejection.detail(), failure);
        }

        String message = failure.getMessage();
        if (looksLikeCertificateAlert(message)) {
            SecurityFailureReason reason = message != null && message.contains("CertificateUnknownAlert")
                    ? SecurityFailureReason.HOSTNAME_MISMATCH
                    : SecurityFailureReason.CERTIFICATE_INVALID;
            return new QuicSecurityException(reason,
                    "QUIC server certificate rejected for " + endpoint + ": " + message, failure);
        }

        return new QuicUnavailableException(classifyUnavailableKind(failure),
                "QUIC handshake to " + endpoint + " is unavailable: "
                        + (message != null ? message : failure.getClass().getSimpleName()), failure);
    }

    /** Maps ordinary (non-security) IO failures to a finer diagnostic kind without changing fallback. */
    /** Package-private pure classifier for deterministic failure-kind tests. */
    static TransportFailureKind classifyUnavailableKind(IOException failure) {
        String text = (failure.getMessage() == null ? "" : failure.getMessage()).toLowerCase(Locale.ROOT);
        if (text.contains("alpn") || text.contains("application protocol")) {
            return TransportFailureKind.ALPN_MISMATCH;
        }
        if (failure instanceof java.net.SocketTimeoutException || text.contains("timed out")
                || text.contains("timeout")) {
            return TransportFailureKind.QUIC_TIMEOUT;
        }
        if (failure instanceof java.net.ConnectException || text.contains("connection refused")
                || text.contains("no listener")) {
            return TransportFailureKind.NO_QUIC_LISTENER;
        }
        if (text.contains("connection closed") || text.contains("peer closed")) {
            return TransportFailureKind.REMOTE_CLOSED;
        }
        if (text.contains("handshake")) {
            return TransportFailureKind.TLS_HANDSHAKE_FAILED;
        }
        return TransportFailureKind.NETWORK_UNAVAILABLE;
    }

    /**
     * agent15 surfaces certificate/hostname alerts to the caller only as a ConnectException
     * message (e.g. "CertificateUnknownAlert: servername does not match"). These are
     * security failures and must not be mistaken for ordinary QUIC unavailability.
     */
    private static boolean looksLikeCertificateAlert(String message) {
        if (message == null) {
            return false;
        }
        String text = message.toLowerCase(Locale.ROOT);
        return text.contains("badcertificatealert")
                || text.contains("certificateunknownalert")
                || text.contains("servername does not match")
                || text.contains("bad_certificate")
                || text.contains("certificate_unknown")
                || text.contains("certificate validation failed");
    }

    private static String requireHost(String host) {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Host must not be blank");
        }
        return host.trim();
    }

    private static String scopeMismatchMessage(PinRotationPolicy policy, String host, int port) {
        CertificatePin current = policy.currentPin();
        if (current.isEndpointBound() && !current.appliesTo(host, port)) {
            return "Certificate pin is scoped to " + current.boundHost() + ":" + current.boundPort()
                    + " and cannot be used for " + host + ":" + port;
        }
        CertificatePin previous = policy.previousPin().orElse(null);
        if (previous != null && previous.isEndpointBound() && !previous.appliesTo(host, port)) {
            return "Previous certificate pin is scoped to " + previous.boundHost() + ":" + previous.boundPort()
                    + " and cannot be used for " + host + ":" + port;
        }
        return "Certificate pin policy cannot be used for " + host + ":" + port;
    }

    private static void closeQuietly(QuicClientConnection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (RuntimeException ignored) {
            // Best-effort cleanup of a failed/half-established client connection.
        }
    }
}

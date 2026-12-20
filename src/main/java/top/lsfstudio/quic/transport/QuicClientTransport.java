package top.lsfstudio.quic.transport;

import tech.kwik.core.QuicClientConnection;
import tech.kwik.core.QuicStream;

import java.io.IOException;
import java.net.ConnectException;
import java.util.Locale;
import java.util.Objects;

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
 * {@code fallbackAllowed() == true}.</p>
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
        Objects.requireNonNull(options, "options");
        String targetHost = requireHost(host);
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Port must be in 1..65535, got " + port);
        }
        if (!pin.appliesTo(targetHost, port)) {
            throw new QuicSecurityException(SecurityFailureReason.PIN_SCOPE_MISMATCH,
                    "Certificate pin is scoped to " + pin.boundHost() + ":" + pin.boundPort()
                            + " and cannot be used for " + targetHost + ":" + port);
        }

        PinnedTrustManager trustManager = new PinnedTrustManager(pin);
        QuicClientConnection connection = null;
        try {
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
            connection = builder.build();
            connection.connect();
            QuicStream stream = connection.createStream(true);
            return new QuicClientSession(connection, stream);
        } catch (QuicTransportException e) {
            closeQuietly(connection);
            throw e;
        } catch (IOException e) {
            closeQuietly(connection);
            throw classifyFailure(targetHost, port, e, trustManager);
        } catch (RuntimeException e) {
            closeQuietly(connection);
            throw e;
        }
    }

    /** Convenience overload that parses the pin text with {@link CertificatePin#parse(String)}. */
    public static QuicClientSession connect(String host, int port, String pinSpec)
            throws QuicTransportException {
        return connect(host, port, pinSpec, QuicClientOptions.defaults());
    }

    /** Convenience overload that parses the pin text with {@link CertificatePin#parse(String)}. */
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

        return new QuicUnavailableException(
                "QUIC handshake to " + endpoint + " is unavailable: "
                        + (message != null ? message : failure.getClass().getSimpleName()), failure);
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
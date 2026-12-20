package top.lsfstudio.quic.transport;

import java.io.IOException;
import java.util.Objects;

/**
 * Base checked exception for failures to establish the QUIC transport.
 *
 * <p>The category is deliberately explicit so the caller can enforce the fallback
 * policy without parsing error messages. Only {@link Category#UNAVAILABLE} may be
 * considered for falling back to the legacy TCP path; {@link Category#SECURITY}
 * must never silently downgrade the connection.</p>
 */
public class QuicTransportException extends IOException {

    private static final long serialVersionUID = 1L;

    public enum Category {
        /** The server certificate or name could not be authenticated. Never fall back. */
        SECURITY,
        /** QUIC transport/handshake was unavailable (timeout, DNS, no listener, ALPN, ...). */
        UNAVAILABLE
    }

    private final Category category;
    private final TransportFailureKind failureKind;

    protected QuicTransportException(Category category, String message, Throwable cause) {
        this(category, defaultKind(category), message, cause);
    }

    protected QuicTransportException(Category category, String message) {
        this(category, defaultKind(category), message, null);
    }

    protected QuicTransportException(Category category, TransportFailureKind failureKind, String message, Throwable cause) {
        super(message, cause);
        this.category = Objects.requireNonNull(category, "category");
        this.failureKind = Objects.requireNonNull(failureKind, "failureKind");
    }

    protected QuicTransportException(Category category, TransportFailureKind failureKind, String message) {
        this(category, failureKind, message, null);
    }

    private static TransportFailureKind defaultKind(Category category) {
        return category == Category.SECURITY ? TransportFailureKind.CERTIFICATE_INVALID : TransportFailureKind.UNKNOWN;
    }

    public Category category() {
        return category;
    }

    /** True only for ordinary QUIC availability failures; false for every security failure. */
    public boolean fallbackAllowed() {
        return category == Category.UNAVAILABLE;
    }

    public boolean isSecurityFailure() {
        return category == Category.SECURITY;
    }

    /** Finer-grained machine-readable classification for diagnostics and compatibility policy. */
    public TransportFailureKind failureKind() {
        return failureKind;
    }
}
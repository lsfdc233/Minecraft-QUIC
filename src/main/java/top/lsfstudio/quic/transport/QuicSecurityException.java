package top.lsfstudio.quic.transport;

import java.util.Objects;

/**
 * A security failure while authenticating the QUIC peer. The connection must not
 * fall back to TCP or any unauthenticated transport after this exception.
 */
public final class QuicSecurityException extends QuicTransportException {

    private static final long serialVersionUID = 1L;

    private final SecurityFailureReason reason;

    public QuicSecurityException(SecurityFailureReason reason, String message, Throwable cause) {
        super(Category.SECURITY, kindFor(reason), message, cause);
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    public QuicSecurityException(SecurityFailureReason reason, String message) {
        this(reason, message, null);
    }

    private static TransportFailureKind kindFor(SecurityFailureReason reason) {
        return switch (reason) {
            case PIN_MISMATCH, PIN_SCOPE_MISMATCH, PREVIOUS_PIN_EXPIRED -> TransportFailureKind.PIN_MISMATCH;
            default -> TransportFailureKind.CERTIFICATE_INVALID;
        };
    }

    /** Machine-readable reason, e.g. PIN_MISMATCH or HOSTNAME_MISMATCH. */
    public SecurityFailureReason reason() {
        return reason;
    }
}
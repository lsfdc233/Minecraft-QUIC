package top.lsfstudio.quic.transport;

/**
 * Ordinary QUIC unavailability: no listener, handshake timeout, DNS/socket error,
 * or another non-security handshake failure. Callers may fall back to TCP according
 * to their own policy.
 */
public final class QuicUnavailableException extends QuicTransportException {

    private static final long serialVersionUID = 1L;

    public QuicUnavailableException(String message, Throwable cause) {
        super(Category.UNAVAILABLE, message, cause);
    }

    public QuicUnavailableException(String message) {
        super(Category.UNAVAILABLE, message);
    }
}

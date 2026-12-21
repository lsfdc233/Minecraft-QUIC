package top.lsfstudio.quic.transport;

/**
 * Machine-readable reasons why the transport rejected the server identity.
 * A failure with this reason is always a security failure and must never trigger a
 * silent fallback to an unauthenticated transport.
 */
public enum SecurityFailureReason {
    /** The configured host:port pin was used for a different endpoint. */
    PIN_SCOPE_MISMATCH,
    /** The server did not present a certificate. */
    NO_SERVER_CERTIFICATE,
    /** The SHA-256 fingerprint of the leaf certificate did not match the pinned value. */
    PIN_MISMATCH,
    /** The certificate matched the previous pin, but its bounded rotation window has ended. */
    PREVIOUS_PIN_EXPIRED,
    /** The pinned leaf certificate is not valid yet. */
    CERTIFICATE_NOT_YET_VALID,
    /** The pinned leaf certificate has expired. */
    CERTIFICATE_EXPIRED,
    /** The pinned certificate could not be encoded or checked. */
    CERTIFICATE_INVALID,
    /** The pinned certificate was valid, but its DNS name did not match the target host. */
    HOSTNAME_MISMATCH
}

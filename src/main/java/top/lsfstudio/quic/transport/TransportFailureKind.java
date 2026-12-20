package top.lsfstudio.quic.transport;

/**
 * Machine-readable connection failure classification for Phase 4 diagnostics/fallback policy.
 * A kind never overrides the coarse SECURITY/UNAVAILABLE category; PIN/TLS reasons remain
 * category SECURITY and therefore fallbackAllowed()==false.
 */
public enum TransportFailureKind {
    NETWORK_UNAVAILABLE,
    QUIC_TIMEOUT,
    NO_QUIC_LISTENER,
    TLS_HANDSHAKE_FAILED,
    CERTIFICATE_INVALID,
    PIN_MISMATCH,
    ALPN_MISMATCH,
    PROTOCOL_INCOMPATIBLE,
    REMOTE_CLOSED,
    UNKNOWN
}

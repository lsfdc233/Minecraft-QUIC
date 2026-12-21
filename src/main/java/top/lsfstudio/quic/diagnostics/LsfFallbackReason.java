package top.lsfstudio.quic.diagnostics;

/** Client-side reasons for leaving the QUIC path for ordinary TCP (one count per fallback decision). */
public enum LsfFallbackReason {
    /** No certificate pin for the logical endpoint and fallback_tcp=true. */
    NO_PIN,
    /** The resolved endpoint address was missing and fallback_tcp=true. */
    UNRESOLVED_ENDPOINT,
    /** The loopback bridge could not be prepared; vanilla TCP was left in place. */
    BRIDGE_SETUP_FAILED,
    /** The Phase 1 tunnel QUIC connect failed with an ordinary availability error. */
    PREFLIGHT_UNAVAILABLE,
    /** An unexpected pre-session failure with fallback_tcp=true. */
    UNEXPECTED_PRE_SESSION_FAILURE
}

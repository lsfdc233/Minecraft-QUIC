package top.lsfstudio.quic.protocol.v2;

/** Version constants for the Packet-aware LSF frame protocol (not the Phase 1 ALPN token). */
public final class ProtocolVersion {
    /** Wire version introduced by the Phase 2B frame codec. */
    public static final int V2 = 2;
    public static final int CURRENT = V2;
    public static final int MIN_SUPPORTED = V2;
    public static final int MAX_SUPPORTED = V2;

    private ProtocolVersion() {
    }
}

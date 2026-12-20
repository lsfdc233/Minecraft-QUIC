package top.lsfstudio.quic.protocol;

/** Wire-level identifiers shared by both halves. No Minecraft/NeoForge imports. */
public final class QuicProtocol {
    /** Human-readable protocol identifier from the design document. */
    public static final String NAME = "LSF-QUIC/1";
    public static final int VERSION = 1;
    /** Phase 1 raw TCP-tunnel ALPN. */
    public static final String ALPN = "lsf-quic/1";
    /**
     * Phase 2C Packet-aware (Frame v2) ALPN. It is a distinct application protocol so a
     * server that only supports the raw tunnel cannot accidentally receive LSF Frames as
     * Minecraft bytes (and vice versa).
     */
    public static final String ALPN_PACKET_V2 = "lsf-quic/2";
    /** Phase 2D: same Frame v2 transport with five explicitly initialized logical streams. */
    public static final String ALPN_MULTI_STREAM_V2 = "lsf-quic/3";
    /** StreamInit (HANDSHAKE payload) version for Phase 2D. */
    public static final int STREAM_INIT_VERSION = 1;

    private QuicProtocol() {
    }
}
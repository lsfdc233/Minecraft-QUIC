package top.lsfstudio.quic.connection;

/** Per-connection transport selection; this is a result, not a user policy such as "auto". */
public enum TransportMode {
    /** Plain vanilla TCP. */
    TCP(false, false, false),
    /** Phase 1: pinned QUIC carrying an opaque Minecraft TCP byte stream. */
    QUIC_TUNNEL_V1(true, false, false),
    /** Phase 2C: pinned QUIC stream carrying LSF Frame v2 wire-level Minecraft packets. */
    QUIC_PACKET_V2(true, true, false),
    /** Phase 2D: one QUIC connection with five explicitly initialized logical streams. */
    QUIC_MULTISTREAM_V2(true, true, true);

    private final boolean quic;
    private final boolean packetAware;
    private final boolean multiStream;

    TransportMode(boolean quic, boolean packetAware, boolean multiStream) {
        this.quic = quic;
        this.packetAware = packetAware;
        this.multiStream = multiStream;
    }

    public boolean usesQuic() {
        return quic;
    }

    public boolean isPacketAware() {
        return packetAware;
    }

    public boolean isMultiStream() {
        return multiStream;
    }
}
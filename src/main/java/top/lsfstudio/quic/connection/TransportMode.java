package top.lsfstudio.quic.connection;

/** Per-connection transport selection; this is a result, not a user policy such as "auto". */
public enum TransportMode {
    /** Plain vanilla TCP. */
    TCP(false, false),
    /** Phase 1: pinned QUIC carrying an opaque Minecraft TCP byte stream. */
    QUIC_TUNNEL_V1(true, false),
    /** Phase 2C: pinned QUIC stream carrying LSF Frame v2 wire-level Minecraft packets. */
    QUIC_PACKET_V2(true, true);

    private final boolean quic;
    private final boolean packetAware;

    TransportMode(boolean quic, boolean packetAware) {
        this.quic = quic;
        this.packetAware = packetAware;
    }

    public boolean usesQuic() {
        return quic;
    }

    public boolean isPacketAware() {
        return packetAware;
    }
}

package top.lsfstudio.quic.protocol.v2;

/** Kinds of application-level frames carried on an LSF QUIC stream. */
public enum FrameType {
    /** A wire-level Minecraft packet: packetId plus its encoded payload. */
    MINECRAFT_PACKET(1),
    /** Capability negotiation (payload format is defined in Phase 2C). */
    HANDSHAKE(2),
    PING(3),
    PONG(4),
    /** Cooperative shutdown; the peer must not send more data frames afterwards. */
    GO_AWAY(5);

    private final int wireId;

    FrameType(int wireId) {
        this.wireId = wireId;
    }

    public int wireId() {
        return wireId;
    }

    public static FrameType fromWireId(int wireId) {
        for (FrameType type : values()) {
            if (type.wireId == wireId) {
                return type;
            }
        }
        throw new IllegalArgumentException("Unknown frame type id " + wireId);
    }
}

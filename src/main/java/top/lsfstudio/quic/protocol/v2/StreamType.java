package top.lsfstudio.quic.protocol.v2;

/** The five logical channels from the design document. */
public enum StreamType {
    CONTROL(0),
    REALTIME(1),
    INTERACTION(2),
    ENTITY(3),
    BULK(4);

    private final int wireId;

    StreamType(int wireId) {
        this.wireId = wireId;
    }

    public int wireId() {
        return wireId;
    }

    public static StreamType fromWireId(int wireId) {
        for (StreamType type : values()) {
            if (type.wireId == wireId) {
                return type;
            }
        }
        throw new IllegalArgumentException("Unknown stream type id " + wireId);
    }
}

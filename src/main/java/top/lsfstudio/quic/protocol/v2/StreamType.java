package top.lsfstudio.quic.protocol.v2;

/** The five logical channels from the design document. */
public enum StreamType {
    CONTROL(0, "Control", 0),
    REALTIME(1, "Realtime", 0),
    INTERACTION(2, "Interaction", 1),
    ENTITY(3, "Entity", 2),
    BULK(4, "Bulk", 3);

    private final int wireId;
    private final String displayName;
    private final int defaultPriority;

    StreamType(int wireId, String displayName, int defaultPriority) {
        this.wireId = wireId;
        this.displayName = displayName;
        this.defaultPriority = defaultPriority;
    }

    /** Human-readable name used by logs/diagnostics; never sent on the wire. */
    public String displayName() {
        return displayName;
    }

    /** Fixed Phase 2D priority (0 = highest, 3 = lowest); scheduling is Phase 3. */
    public int defaultPriority() {
        return defaultPriority;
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
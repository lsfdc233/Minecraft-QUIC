package top.lsfstudio.quic.protocol.v2;

import java.util.Arrays;
import java.util.Objects;

/**
 * Phase 2D StreamInit payload carried by a HANDSHAKE Frame. Fixed 25-byte wire format
 * defined in docs/protocol/stream-routing.md. It is exchanged once in each direction on
 * every logical QUIC stream before any MINECRAFT_PACKET is allowed on that stream.
 */
public final class StreamInit {
    public static final int PAYLOAD_SIZE = 25;
    public static final int NONCE_SIZE = 16;
    public static final int SUPPORTED_VERSION = 1;
    private static final byte[] MAGIC = {'L', 'S', 'I', 'N'};

    public enum MessageType {
        REQUEST(1),
        ACCEPT(2),
        REJECT(3);

        private final int wireId;

        MessageType(int wireId) {
            this.wireId = wireId;
        }

        public int wireId() {
            return wireId;
        }

        public static MessageType fromWireId(int wireId) {
            for (MessageType type : values()) {
                if (type.wireId == wireId) {
                    return type;
                }
            }
            throw new IllegalArgumentException("Unknown StreamInit message type " + wireId);
        }
    }

    public enum Status {
        OK(0),
        UNSUPPORTED_INIT_VERSION(1),
        UNSUPPORTED_FRAME_VERSION(2),
        UNSUPPORTED_STREAM_TYPE(3),
        ALREADY_BOUND(4),
        TOO_MANY_STREAMS(5),
        NONCE_MISMATCH(6),
        INVALID_STATE(7),
        INTERNAL_ERROR(8);

        private final int wireId;

        Status(int wireId) {
            this.wireId = wireId;
        }

        public int wireId() {
            return wireId;
        }

        public static Status fromWireId(int wireId) {
            for (Status status : values()) {
                if (status.wireId == wireId) {
                    return status;
                }
            }
            throw new IllegalArgumentException("Unknown StreamInit status " + wireId);
        }
    }

    private final MessageType messageType;
    private final StreamType streamType;
    private final byte[] connectionNonce;
    private final Status status;

    private StreamInit(MessageType messageType, StreamType streamType, byte[] connectionNonce, Status status) {
        this.messageType = Objects.requireNonNull(messageType, "messageType");
        this.streamType = Objects.requireNonNull(streamType, "streamType");
        this.status = Objects.requireNonNull(status, "status");
        Objects.requireNonNull(connectionNonce, "connectionNonce");
        if (connectionNonce.length != NONCE_SIZE) {
            throw new IllegalArgumentException("connectionNonce must be exactly " + NONCE_SIZE + " bytes");
        }
        if ((messageType == MessageType.REQUEST || messageType == MessageType.ACCEPT) && status != Status.OK) {
            throw new IllegalArgumentException(messageType + " must carry Status.OK");
        }
        if (messageType == MessageType.REJECT && status == Status.OK) {
            throw new IllegalArgumentException("REJECT must carry a non-OK status");
        }
        this.connectionNonce = connectionNonce.clone();
    }

    public static StreamInit request(StreamType streamType, byte[] connectionNonce) {
        return new StreamInit(MessageType.REQUEST, streamType, connectionNonce, Status.OK);
    }

    public static StreamInit accept(StreamType streamType, byte[] connectionNonce) {
        return new StreamInit(MessageType.ACCEPT, streamType, connectionNonce, Status.OK);
    }

    public static StreamInit reject(StreamType streamType, byte[] connectionNonce, Status status) {
        return new StreamInit(MessageType.REJECT, streamType, connectionNonce, status);
    }

    public MessageType messageType() {
        return messageType;
    }

    public StreamType streamType() {
        return streamType;
    }

    public byte[] connectionNonce() {
        return connectionNonce.clone();
    }

    public Status status() {
        return status;
    }

    /** Serializes the fixed 25-byte payload (without any Frame header). */
    public byte[] encode() {
        byte[] out = new byte[PAYLOAD_SIZE];
        System.arraycopy(MAGIC, 0, out, 0, MAGIC.length);
        out[4] = (byte) SUPPORTED_VERSION;
        out[5] = (byte) messageType.wireId;
        out[6] = (byte) ProtocolVersion.CURRENT;
        out[7] = (byte) streamType.wireId();
        System.arraycopy(connectionNonce, 0, out, 8, NONCE_SIZE);
        out[24] = (byte) status.wireId;
        return out;
    }

    public static StreamInit decode(byte[] payload) {
        Objects.requireNonNull(payload, "payload");
        if (payload.length != PAYLOAD_SIZE) {
            throw new IllegalArgumentException("StreamInit payload must be exactly " + PAYLOAD_SIZE + " bytes, got " + payload.length);
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (payload[i] != MAGIC[i]) {
                throw new IllegalArgumentException("bad StreamInit magic");
            }
        }
        int initVersion = payload[4] & 0xFF;
        if (initVersion != SUPPORTED_VERSION) {
            throw new IllegalArgumentException("unsupported StreamInit version " + initVersion);
        }
        MessageType type = MessageType.fromWireId(payload[5] & 0xFF);
        int frameVersion = payload[6] & 0xFF;
        if (frameVersion != ProtocolVersion.CURRENT) {
            throw new IllegalArgumentException("unsupported Frame version in StreamInit: " + frameVersion);
        }
        StreamType streamType = StreamType.fromWireId(payload[7] & 0xFF);
        byte[] nonce = Arrays.copyOfRange(payload, 8, 8 + NONCE_SIZE);
        Status status = Status.fromWireId(payload[24] & 0xFF);
        return new StreamInit(type, streamType, nonce, status);
    }

    /**
     * Converts this message to its HANDSHAKE frame. The caller still assigns the
     * sequence; Phase 2D initialization always uses sequence 1 in the sender direction.
     */
    public Frame toFrame(long sequence) {
        return new Frame(FrameType.HANDSHAKE, 0, streamType, streamType.defaultPriority(),
                sequence, Frame.DEPENDENCY_NONE, 0, encode());
    }

    /** Decodes a HANDSHAKE frame and validates all loopback/stream-semantic constraints. */
    public static StreamInit decodeFromFrame(Frame frame) {
        Objects.requireNonNull(frame, "frame");
        if (frame.frameType() != FrameType.HANDSHAKE) {
            throw new IllegalArgumentException("StreamInit requires FrameType.HANDSHAKE, got " + frame.frameType());
        }
        if (frame.sequence() != 1L) {
            throw new IllegalArgumentException("StreamInit must use sequence 1, got " + frame.sequence());
        }
        if (frame.dependency() != Frame.DEPENDENCY_NONE) {
            throw new IllegalArgumentException("StreamInit requires dependency=0");
        }
        if (frame.packetId() != 0) {
            throw new IllegalArgumentException("StreamInit requires packetId=0");
        }
        StreamInit message = decode(frame.payload());
        if (frame.streamType() != message.streamType()) {
            throw new IllegalArgumentException("Frame streamType " + frame.streamType() + " does not match StreamInit " + message.streamType());
        }
        if (frame.priority() != message.streamType().defaultPriority()) {
            throw new IllegalArgumentException("StreamInit priority " + frame.priority() + " does not match default " + message.streamType().defaultPriority());
        }
        return message;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof StreamInit other)) {
            return false;
        }
        return messageType == other.messageType && streamType == other.streamType
                && status == other.status && Arrays.equals(connectionNonce, other.connectionNonce);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(messageType, streamType, status);
        return 31 * result + Arrays.hashCode(connectionNonce);
    }

    @Override
    public String toString() {
        return "StreamInit[" + messageType + ", " + streamType + ", status=" + status + "]";
    }
}

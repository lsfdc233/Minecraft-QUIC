package top.lsfstudio.quic.protocol.v2;

import java.io.IOException;
import java.util.Objects;

/** Checked protocol/codec failure with a stable machine-readable error code. */
public final class FrameFormatException extends IOException {
    public enum ErrorCode {
        BAD_MAGIC,
        UNSUPPORTED_VERSION,
        UNSUPPORTED_FRAME_TYPE,
        UNSUPPORTED_FLAGS,
        UNSUPPORTED_STREAM_TYPE,
        INVALID_PRIORITY,
        INVALID_SEQUENCE,
        INVALID_DEPENDENCY,
        INVALID_PACKET_ID,
        VARINT_MALFORMED,
        VARINT_OVERFLOW,
        FRAME_TOO_LARGE,
        PAYLOAD_TOO_LARGE,
        TRUNCATED_FRAME,
        TRAILING_DATA
    }

    private final ErrorCode errorCode;

    public FrameFormatException(ErrorCode errorCode, String message) {
        super(Objects.requireNonNull(errorCode, "errorCode") + ": " + message);
        this.errorCode = errorCode;
    }

    public ErrorCode errorCode() {
        return errorCode;
    }
}

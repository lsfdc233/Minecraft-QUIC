package top.lsfstudio.quic.diagnostics;

import java.util.Objects;

/** Last observed dedicated-server QUIC listener state; updated only at start/stop. */
public record LsfServiceStatus(
        boolean running,
        int listenPort,
        String bindAddress,
        boolean packetAware,
        boolean multiStream,
        long changedAtMillis
) {
    public LsfServiceStatus {
        Objects.requireNonNull(bindAddress, "bindAddress");
    }

    /** A stopped status stamped with the current time, so observers know when the listener went down. */
    public static LsfServiceStatus stopped() {
        return new LsfServiceStatus(false, -1, "", false, false, System.currentTimeMillis());
    }
}

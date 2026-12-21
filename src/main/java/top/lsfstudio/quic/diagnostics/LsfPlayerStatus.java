package top.lsfstudio.quic.diagnostics;

import java.util.Objects;

/** One row for the Phase 5C {@code players} view. Supply-side wiring to Minecraft players is not part of this minimal phase. */
public record LsfPlayerStatus(String name, String transportMode, String quicState) {
    public LsfPlayerStatus {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(transportMode, "transportMode");
        Objects.requireNonNull(quicState, "quicState");
    }
}

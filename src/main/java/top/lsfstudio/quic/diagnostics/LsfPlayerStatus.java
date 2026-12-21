package top.lsfstudio.quic.diagnostics;

import java.util.Objects;

/**
 * One row for the Phase 5C {@code players} view. No trustworthy player-to-QUIC mapping exists in
 * this phase, so the server default returns an empty list with an explicit note instead of
 * fabricating rows; this record is the extension point for a future real mapping.
 */
public record LsfPlayerStatus(String name, String transportMode, String quicState) {
    public LsfPlayerStatus {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(transportMode, "transportMode");
        Objects.requireNonNull(quicState, "quicState");
    }
}

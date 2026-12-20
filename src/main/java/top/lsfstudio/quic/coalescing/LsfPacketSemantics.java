package top.lsfstudio.quic.coalescing;

/**
 * Explicit semantic categories that may (only after explicit registration) be replaced while
 * still unsent. These are deliberately narrow state-snapshot categories. Absence from
 * LsfPacketSemanticRegistry means NON-coalescable: attacks, interactions, item use, teleport
 * confirmations, one-shot operations and ordered state transitions must never be registered here.
 */
public enum LsfPacketSemantics {
    PLAYER_POSITION_SNAPSHOT,
    PLAYER_POSITION_ROTATION_SNAPSHOT,
    PLAYER_ROTATION_SNAPSHOT,
    ENTITY_POSITION_SNAPSHOT,
    ENTITY_POSITION_ROTATION_SNAPSHOT,
    ENTITY_ROTATION_SNAPSHOT
}

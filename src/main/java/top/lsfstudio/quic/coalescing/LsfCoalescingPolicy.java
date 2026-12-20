package top.lsfstudio.quic.coalescing;

import java.util.Objects;
import java.util.Optional;

/**
 * Decides whether an incoming not-yet-sequenced snapshot may replace a queued unsent packet.
 * It requires the same StreamType, exact packet Class, Direction, ProtocolState and slotKey,
 * and identical explicitly registered snapshot semantics. The coalescer invokes this only
 * for the tail of a stream's pending staging queue, so no intervening frame is reordered.
 */
public final class LsfCoalescingPolicy {
    private final LsfPacketSemanticRegistry registry;

    public LsfCoalescingPolicy(LsfPacketSemanticRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    public LsfPacketSemanticRegistry registry() {
        return registry;
    }

    public Optional<LsfPacketSemantics> semanticsOf(LsfPacketDescriptor descriptor) {
        return registry.lookup(descriptor);
    }

    public boolean isCoalescable(LsfPacketDescriptor descriptor) {
        return registry.lookup(descriptor).isPresent();
    }

    public boolean canCoalesce(LsfPacketDescriptor queued, LsfPacketDescriptor incoming) {
        if (queued == null || incoming == null) {
            return false;
        }
        if (queued.streamType() != incoming.streamType()
                || queued.direction() != incoming.direction()
                || queued.state() != incoming.state()) {
            return false;
        }
        if (queued.packetClass() != incoming.packetClass()) {
            return false;
        }
        if (!queued.slotKey().equals(incoming.slotKey())) {
            return false;
        }
        Optional<LsfPacketSemantics> queuedSemantics = registry.lookup(queued);
        if (queuedSemantics.isEmpty()) {
            return false;
        }
        return queuedSemantics.equals(registry.lookup(incoming));
    }
}

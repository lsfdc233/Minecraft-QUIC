package top.lsfstudio.quic.coalescing;

import top.lsfstudio.quic.stream.LsfPacketClassifier.Direction;
import top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Deny-by-default, explicit whitelist for coalescable packet semantics. Key = exact packet
 * Class identity + Direction + ProtocolState. Subclasses and similarly named classes do not
 * match; no string heuristics are used. Every registration states its semantic category.
 * This core contains NO production packet registrations: the game integration must add one
 * only after proving that replacing that exact unsent snapshot is semantically safe.
 */
public final class LsfPacketSemanticRegistry {
    private record Key(Class<?> packetClass, Direction direction, ProtocolState state) {
    }

    private final ConcurrentHashMap<Key, LsfPacketSemantics> entries = new ConcurrentHashMap<>();

    public LsfPacketSemanticRegistry() {
    }

    /** Registers an exact packet class/direction/state with its explicit snapshot semantics. */
    public void register(Class<?> packetClass, Direction direction, ProtocolState state, LsfPacketSemantics semantics) {
        Objects.requireNonNull(packetClass, "packetClass");
        Objects.requireNonNull(direction, "direction");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(semantics, "semantics");
        Key key = new Key(packetClass, direction, state);
        LsfPacketSemantics previous = entries.putIfAbsent(key, semantics);
        if (previous != null) {
            throw new IllegalArgumentException("Duplicate coalescing semantics for " + key);
        }
    }

    public Optional<LsfPacketSemantics> lookup(Class<?> packetClass, Direction direction, ProtocolState state) {
        Objects.requireNonNull(packetClass, "packetClass");
        Objects.requireNonNull(direction, "direction");
        Objects.requireNonNull(state, "state");
        return Optional.ofNullable(entries.get(new Key(packetClass, direction, state)));
    }

    public Optional<LsfPacketSemantics> lookup(LsfPacketDescriptor descriptor) {
        Objects.requireNonNull(descriptor, "descriptor");
        return lookup(descriptor.packetClass(), descriptor.direction(), descriptor.state());
    }

    public boolean isCoalescable(Class<?> packetClass, Direction direction, ProtocolState state) {
        return lookup(packetClass, direction, state).isPresent();
    }

    public int size() {
        return entries.size();
    }
}

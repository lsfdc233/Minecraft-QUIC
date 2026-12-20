package top.lsfstudio.quic.backpressure;

import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Cooperative writable state for Phase 3 writers. A blocked stream (Kwik send buffer full)
 * must not consume further scheduling turns; a non-writable connection blocks all streams.
 * This class only tracks state and performs no blocking IO itself.
 */
public final class LsfFlowController {
    private boolean connectionWritable = true;
    private final EnumSet<StreamType> blockedStreams = EnumSet.noneOf(StreamType.class);

    public synchronized void setConnectionWritable(boolean writable) {
        this.connectionWritable = writable;
    }

    public synchronized boolean isConnectionWritable() {
        return connectionWritable;
    }

    public synchronized void blockStream(StreamType type) {
        blockedStreams.add(Objects.requireNonNull(type, "type"));
    }

    public synchronized void unblockStream(StreamType type) {
        blockedStreams.remove(Objects.requireNonNull(type, "type"));
    }

    public synchronized boolean isStreamBlocked(StreamType type) {
        return blockedStreams.contains(Objects.requireNonNull(type, "type"));
    }

    public synchronized boolean isWritable(StreamType type) {
        return connectionWritable && !blockedStreams.contains(Objects.requireNonNull(type, "type"));
    }

    public synchronized Set<StreamType> blockedStreams() {
        return Collections.unmodifiableSet(EnumSet.copyOf(blockedStreams));
    }

    public synchronized void reset() {
        connectionWritable = true;
        blockedStreams.clear();
    }
}

package top.lsfstudio.quic.diagnostics;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Bounded LRU of logical endpoint keys that established a QUIC session in this JVM. The ordinal
 * returned by {@link #recordEstablished(String)} is 1 for the first established session, 2 for the
 * next one for the same endpoint (counted as one reconnect), and so on. Eviction forgets old
 * endpoints so the tracker cannot grow without bound; the count is process-lifetime, not persisted.
 */
public final class LsfReconnectTracker {
    private final int capacity;
    private final LinkedHashMap<String, Integer> sessionsByEndpoint;

    public LsfReconnectTracker(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        this.capacity = capacity;
        this.sessionsByEndpoint = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                return size() > LsfReconnectTracker.this.capacity;
            }
        };
    }

    public synchronized int recordEstablished(String endpointKey) {
        Objects.requireNonNull(endpointKey, "endpointKey");
        int ordinal = sessionsByEndpoint.getOrDefault(endpointKey, 0) + 1;
        sessionsByEndpoint.put(endpointKey, ordinal);
        return ordinal;
    }

    public synchronized int trackedEndpoints() {
        return sessionsByEndpoint.size();
    }

    public int capacity() {
        return capacity;
    }

    public synchronized void reset() {
        sessionsByEndpoint.clear();
    }
}

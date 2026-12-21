package top.lsfstudio.quic.diagnostics;

import top.lsfstudio.quic.connection.LsfConnectionContext;
import top.lsfstudio.quic.transport.QuicTransportException;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Process-local, in-memory diagnostics registry for Phase 5A/5C. No thread, timer, file or log is
 * created: connections register when their {@link LsfConnectionContext} is created and unregister
 * when that context closes. Snapshots are assembled only when a caller asks for one.
 *
 * <p>Connections are keyed by the context's process-unique id (never by port or stream id), so two
 * simultaneous sessions cannot overwrite each other's counters. All methods are safe for
 * concurrent relay threads and admin readers. Nothing here is persisted across JVM restarts.</p>
 */
public final class LsfDiagnosticsManager {
    /** Maximum number of recent failure labels retained in memory. */
    public static final int MAX_RECENT_FAILURES = 32;
    /** Maximum number of logical endpoints remembered for reconnect counting. */
    public static final int RECONNECT_TRACKER_CAPACITY = 64;

    private record Registration(LsfConnectionContext context, LsfRole role, LsfConnectionMetrics metrics) {
    }

    private static final ConcurrentHashMap<Long, Registration> ACTIVE = new ConcurrentHashMap<>();
    private static final AtomicLong TOTAL_CONNECTIONS_CREATED = new AtomicLong();
    private static final AtomicLong TOTAL_CONNECTIONS_CLOSED = new AtomicLong();
    private static final AtomicLong RECONNECT_COUNT = new AtomicLong();
    private static final EnumMap<LsfFallbackReason, AtomicLong> FALLBACKS = new EnumMap<>(LsfFallbackReason.class);
    private static final ArrayDeque<LsfFailureRecord> RECENT_FAILURES = new ArrayDeque<>();
    private static final LsfReconnectTracker RECONNECTS = new LsfReconnectTracker(RECONNECT_TRACKER_CAPACITY);
    private static volatile LsfServiceStatus serviceStatus = LsfServiceStatus.stopped();

    static {
        for (LsfFallbackReason reason : LsfFallbackReason.values()) {
            FALLBACKS.put(reason, new AtomicLong());
        }
    }

    private LsfDiagnosticsManager() {
    }

    /**
     * Starts tracking one negotiated connection. Callers must pair this with context close;
     * {@link LsfConnectionContext#close()} removes the entry automatically (idempotently).
     */
    public static LsfConnectionMetrics attachContext(LsfConnectionContext context, LsfRole role) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(role, "role");
        LsfConnectionMetrics metrics = new LsfConnectionMetrics(context.id());
        Registration previous = ACTIVE.putIfAbsent(context.id(), new Registration(context, role, metrics));
        if (previous != null) {
            throw new IllegalStateException("connection " + context.id() + " is already tracked");
        }
        TOTAL_CONNECTIONS_CREATED.incrementAndGet();
        return metrics;
    }

    /** Metrics handle for an active tracked connection, or null. */
    public static LsfConnectionMetrics metricsFor(long connectionId) {
        Registration registration = ACTIVE.get(connectionId);
        return registration == null ? null : registration.metrics();
    }

    /** Removes a closed context from the active snapshot. Repeated calls are harmless. */
    public static void onContextClosed(long connectionId) {
        if (ACTIVE.remove(connectionId) != null) {
            TOTAL_CONNECTIONS_CLOSED.incrementAndGet();
        }
    }

    /** Records an established client QUIC session for host:port and returns its reconnect ordinal. */
    public static int recordClientSessionEstablished(String host, int port) {
        Objects.requireNonNull(host, "host");
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty() || port < 1 || port > 65535) {
            return 1;
        }
        int ordinal = RECONNECTS.recordEstablished(normalized + ":" + port);
        if (ordinal > 1) {
            RECONNECT_COUNT.incrementAndGet();
        }
        return ordinal;
    }

    /** Counts one decision to fall back to plain TCP, attributed to its reason. */
    public static void recordFallback(LsfFallbackReason reason) {
        Objects.requireNonNull(reason, "reason");
        FALLBACKS.get(reason).incrementAndGet();
    }

    /**
     * Appends a bounded recent-failure label. {@code source} and {@code detail} must be short
     * machine-readable constants (for example "multi-preflight" and "QUIC_TIMEOUT"), not exception
     * messages that could carry user addresses.
     */
    public static void recordFailure(LsfRole role, String source, String detail) {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(detail, "detail");
        synchronized (RECENT_FAILURES) {
            RECENT_FAILURES.addLast(new LsfFailureRecord(System.currentTimeMillis(), role, source, detail));
            while (RECENT_FAILURES.size() > MAX_RECENT_FAILURES) {
                RECENT_FAILURES.removeFirst();
            }
        }
    }

    /** Called by the dedicated-server listener when it starts, fails, or stops. */
    public static void setServiceStatus(LsfServiceStatus status) {
        serviceStatus = Objects.requireNonNull(status, "status");
    }

    /** One consistent-by-value in-memory snapshot; never performs disk or network IO. */
    public static LsfTransportMetrics snapshot() {
        long now = System.currentTimeMillis();
        List<LsfConnectionSnapshot> connections = new ArrayList<>();
        for (Registration registration : ACTIVE.values()) {
            LsfConnectionContext context = registration.context();
            // Read the lifecycle state exactly once. Checking isClosed() and then calling state()
            // again let a concurrent close publish state=CLOSED inside the active list (review M1).
            LsfConnectionContext.State state = context.state();
            if (state == LsfConnectionContext.State.CLOSED) {
                continue; // close() removes concurrently; never publish an already-closed session as active
            }
            LsfConnectionMetrics metrics = registration.metrics();
            connections.add(new LsfConnectionSnapshot(
                    context.id(),
                    registration.role(),
                    context.mode(),
                    state.name(),
                    context.targetHost(),
                    context.targetPort(),
                    Math.max(0L, now - metrics.createdAtMillis()),
                    metrics.reconnectOrdinal(),
                    metrics.sampleRelay(),
                    metrics.sampleQuic()));
        }
        connections.sort(Comparator.comparingLong(LsfConnectionSnapshot::id));
        EnumMap<LsfFallbackReason, Long> fallbacks = new EnumMap<>(LsfFallbackReason.class);
        long fallbackCount = 0L;
        for (LsfFallbackReason reason : LsfFallbackReason.values()) {
            long count = FALLBACKS.get(reason).get();
            fallbacks.put(reason, count);
            fallbackCount += count;
        }
        List<LsfFailureRecord> failures;
        synchronized (RECENT_FAILURES) {
            failures = List.copyOf(RECENT_FAILURES);
        }
        return new LsfTransportMetrics(now, serviceStatus, TOTAL_CONNECTIONS_CREATED.get(),
                TOTAL_CONNECTIONS_CLOSED.get(), fallbackCount, fallbacks, RECONNECT_COUNT.get(),
                connections, failures);
    }

    /**
     * Stable one-token label for a recent-failure detail. Transport failures use the
     * machine-readable {@code TransportFailureKind} (with a {@code SECURITY_} prefix for security
     * failures); other throwables use their simple class name (unwrapping CompletionException /
     * ExecutionException, and falling back to {@code UNKNOWN_ERROR} for anonymous classes).
     * Exception messages are never included, so addresses and player data cannot leak.
     */
    public static String failureLabel(Throwable failure) {
        Objects.requireNonNull(failure, "failure");
        if (failure instanceof QuicTransportException transport) {
            String kind = transport.failureKind().name();
            return transport.isSecurityFailure() ? "SECURITY_" + kind : kind;
        }
        if ((failure instanceof CompletionException || failure instanceof ExecutionException)
                && failure.getCause() != null) {
            return failureLabel(failure.getCause());
        }
        String simpleName = failure.getClass().getSimpleName();
        return simpleName.isEmpty() ? "UNKNOWN_ERROR" : simpleName;
    }

    /** Test-only: clears every in-memory counter, the registry and bounded failure history. */
    public static void resetForTests() {
        ACTIVE.clear();
        TOTAL_CONNECTIONS_CREATED.set(0L);
        TOTAL_CONNECTIONS_CLOSED.set(0L);
        RECONNECT_COUNT.set(0L);
        for (AtomicLong counter : FALLBACKS.values()) {
            counter.set(0L);
        }
        synchronized (RECENT_FAILURES) {
            RECENT_FAILURES.clear();
        }
        RECONNECTS.reset();
        serviceStatus = LsfServiceStatus.stopped();
    }
}

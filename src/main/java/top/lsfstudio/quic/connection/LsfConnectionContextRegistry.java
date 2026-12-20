package top.lsfstudio.quic.connection;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Short-lived pre-connect hand-off from a negotiation to the Netty channel for that
 * connection. The registry is keyed by the loopback endpoint port that the game will
 * connect to: client loopback listener port, or server backend socket's local source
 * port. Entries MUST be removed with take* when the channel activates; the long-lived
 * per-connection state is stored on the channel, not here.
 */
public final class LsfConnectionContextRegistry {
    private static final ConcurrentHashMap<Integer, LsfConnectionContext> CLIENT_LOOPBACK = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, LsfConnectionContext> SERVER_BACKEND = new ConcurrentHashMap<>();

    private LsfConnectionContextRegistry() {
    }

    public static void registerClientLoopback(int loopbackPort, LsfConnectionContext context) {
        register(CLIENT_LOOPBACK, loopbackPort, context, "client");
    }

    public static LsfConnectionContext takeClientLoopback(int loopbackPort) {
        return CLIENT_LOOPBACK.remove(loopbackPort);
    }

    public static void registerServerBackend(int sourcePort, LsfConnectionContext context) {
        register(SERVER_BACKEND, sourcePort, context, "server");
    }

    public static LsfConnectionContext takeServerBackend(int sourcePort) {
        return SERVER_BACKEND.remove(sourcePort);
    }

    /** Closes and removes entries that never reached a channel, e.g. on stop or in tests. */
    public static void clear() {
        CLIENT_LOOPBACK.values().forEach(LsfConnectionContext::close);
        SERVER_BACKEND.values().forEach(LsfConnectionContext::close);
        CLIENT_LOOPBACK.clear();
        SERVER_BACKEND.clear();
    }

    /** Closes and removes only server-side entries that never reached a channel. */
    public static void clearServerHandoffs() {
        SERVER_BACKEND.values().forEach(LsfConnectionContext::close);
        SERVER_BACKEND.clear();
    }

    public static int pendingClientHandoffs() {
        return CLIENT_LOOPBACK.size();
    }

    public static int pendingServerHandoffs() {
        return SERVER_BACKEND.size();
    }

    private static void register(
            ConcurrentHashMap<Integer, LsfConnectionContext> map,
            int port,
            LsfConnectionContext context,
            String role
    ) {
        Objects.requireNonNull(context, "context");
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be in 1..65535, got " + port);
        }
        if (!context.mode().isPacketAware()) {
            throw new IllegalArgumentException("only packet-aware contexts may enter the hand-off registry");
        }
        LsfConnectionContext previous = map.putIfAbsent(port, context);
        if (previous != null) {
            throw new IllegalStateException("context already registered for " + role + " port " + port);
        }
    }
}
package top.lsfstudio.quic.connection;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Short-lived pre-connect hand-off from a negotiation to the Netty channel for that
 * connection. The registry is keyed by the complete local endpoint (address + port) that
 * the game will connect to or from: the client's loopback listener address, or the
 * server backend socket's local source address. Matching only the port was too weak
 * because another loopback connection could collide with a transient port.
 * Entries MUST be removed with take* when the channel activates; the long-lived
 * per-connection state is stored on the channel, not here.
 */
public final class LsfConnectionContextRegistry {
    private static final ConcurrentHashMap<InetSocketAddress, LsfConnectionContext> CLIENT_LOOPBACK = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<InetSocketAddress, LsfConnectionContext> SERVER_BACKEND = new ConcurrentHashMap<>();

    private LsfConnectionContextRegistry() {
    }

    public static void registerClientLoopback(InetSocketAddress loopbackEndpoint, LsfConnectionContext context) {
        register(CLIENT_LOOPBACK, loopbackEndpoint, context, "client");
    }

    public static LsfConnectionContext takeClientLoopback(InetSocketAddress loopbackEndpoint) {
        Objects.requireNonNull(loopbackEndpoint, "loopbackEndpoint");
        return CLIENT_LOOPBACK.remove(loopbackEndpoint);
    }

    public static void registerServerBackend(InetSocketAddress sourceEndpoint, LsfConnectionContext context) {
        register(SERVER_BACKEND, sourceEndpoint, context, "server");
    }

    public static LsfConnectionContext takeServerBackend(InetSocketAddress sourceEndpoint) {
        Objects.requireNonNull(sourceEndpoint, "sourceEndpoint");
        return SERVER_BACKEND.remove(sourceEndpoint);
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
            ConcurrentHashMap<InetSocketAddress, LsfConnectionContext> map,
            InetSocketAddress endpoint,
            LsfConnectionContext context,
            String role
    ) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(endpoint, "endpoint");
        InetAddress address = endpoint.getAddress();
        if (address == null) {
            throw new IllegalArgumentException("endpoint must be resolved: " + endpoint);
        }
        if (!address.isLoopbackAddress()) {
            throw new IllegalArgumentException("handoff endpoint must be a loopback address: " + endpoint);
        }
        int port = endpoint.getPort();
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be in 1..65535, got " + port);
        }
        if (!context.mode().isPacketAware()) {
            throw new IllegalArgumentException("only packet-aware contexts may enter the hand-off registry");
        }
        LsfConnectionContext previous = map.putIfAbsent(endpoint, context);
        if (previous != null) {
            throw new IllegalStateException("context already registered for " + role + " endpoint " + endpoint);
        }
    }
}
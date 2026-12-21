package top.lsfstudio.quic.connection;

import io.netty.channel.Channel;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase 5D server-side semantic address projection.
 *
 * <p>The QUIC backend TCP channel is a loopback socket. The only server-observed transport
 * peer is the immutable endpoint captured on the matching {@link LsfConnectionContext}
 * (Kwik {@code ServerConnection#getInitialRemoteAddress()} for lsf-quic/2 and lsf-quic/3).
 * This class decides whether that endpoint may be projected onto the Minecraft/Youer
 * {@code Connection} semantic address and, if so, writes the {@code address} field with a
 * guarded reflective write.</p>
 *
 * <p>It never reads Minecraft packet fields (server address/hostname, custom payload, login
 * data) and never changes a plain TCP channel or a legacy /1 raw tunnel: those have no LSF
 * context attribute. The Netty channel's physical {@code remoteAddress()} is not changed.</p>
 */
public final class LsfAddressProjection {
    private static final Logger LOGGER = LoggerFactory.getLogger("lsf_quic");

    private static final AtomicBoolean PROJECTION_WARNING_LOGGED = new AtomicBoolean(false);

    @Nullable
    private static volatile Field addressField;
    private static volatile boolean addressFieldResolved;

    private LsfAddressProjection() {
    }

    /**
     * Pure projection decision: returns the exact server-observed initial UDP endpoint only for
     * an active, non-closed packet-aware (/2 or /3) context that carries a resolved address.
     * Returns null for client/legacy contexts, a context that is still negotiating or already
     * closed, a non-packet-aware context, and for a missing/unresolved endpoint.
     */
    @Nullable
    public static InetSocketAddress projectionCandidate(@Nullable LsfConnectionContext context) {
        if (context == null || !context.isActive() || context.isClosed() || !context.isPacketAware()) {
            return null;
        }
        InetSocketAddress remote = context.remoteAddress();
        if (remote == null || remote.getAddress() == null) {
            return null;
        }
        return remote;
    }

    /**
     * Server-side lookup seam: reads the one-shot LSF context attribute installed on this
     * connection's channel and applies {@link #projectionCandidate(LsfConnectionContext)}.
     * Clientbound connections, plain TCP and /1 raw tunnels (no context) return null.
     */
    @Nullable
    public static InetSocketAddress observedRemoteAddress(@Nullable Connection connection) {
        if (connection == null || connection.getDirection() != PacketFlow.SERVERBOUND) {
            return null;
        }
        Channel channel = connection.channel();
        if (channel == null) {
            return null;
        }
        return projectionCandidate(LsfPacketPipeline.context(channel));
    }

    /**
     * Projects the server-observed initial UDP endpoint onto the Minecraft/Youer Connection's
     * semantic address field. Called only at the TAIL of Connection.channelActive, after
     * LsfPacketPipeline has consumed its one-shot handoff and installed the context.
     *
     * @return true only when an eligible context was present and the field write succeeded
     */
    public static boolean project(@Nullable Connection connection) {
        try {
            InetSocketAddress peer = observedRemoteAddress(connection);
            if (peer == null) {
                return false;
            }
            if (!writeAddressField(connection, peer)) {
                return false;
            }
            LOGGER.info("LSF QUIC Phase 5D: projected server-observed initial UDP endpoint onto Connection.address (port={})",
                    peer.getPort());
            return true;
        } catch (RuntimeException e) {
            warnProjectionFailureOnce(e);
            return false;
        }
    }

    private static boolean writeAddressField(Connection connection, SocketAddress peer) {
        Field field = connectionAddressField();
        if (field == null) {
            return false;
        }
        try {
            field.set(connection, peer);
            return true;
        } catch (IllegalAccessException | IllegalArgumentException e) {
            warnProjectionFailureOnce(e);
            return false;
        }
    }

    @Nullable
    private static Field connectionAddressField() {
        Field cached = addressField;
        if (cached != null) {
            return cached;
        }
        synchronized (LsfAddressProjection.class) {
            cached = addressField;
            if (cached != null) {
                return cached;
            }
            if (addressFieldResolved) {
                return null;
            }
            addressFieldResolved = true;
            try {
                Field field = Connection.class.getDeclaredField("address");
                if (field.getType() != SocketAddress.class) {
                    warnProjectionFailureOnce(new IllegalStateException(
                            "Connection.address has unexpected type " + field.getType().getName()));
                    return null;
                }
                field.setAccessible(true);
                addressField = field;
                return field;
            } catch (ReflectiveOperationException | RuntimeException e) {
                warnProjectionFailureOnce(e);
                return null;
            }
        }
    }

    private static void warnProjectionFailureOnce(Throwable failure) {
        if (PROJECTION_WARNING_LOGGED.compareAndSet(false, true)) {
            LOGGER.warn("LSF QUIC Phase 5D: cannot project the observed UDP endpoint onto Connection.address; "
                    + "vanilla/loopback address semantics are retained where the address field is read directly "
                    + "(the getRemoteAddress override still applies while the LSF context is active): {}",
                    failure.toString());
            LOGGER.debug("LSF QUIC Phase 5D address projection failure detail", failure);
        }
    }
}

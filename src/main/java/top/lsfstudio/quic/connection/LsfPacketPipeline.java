package top.lsfstudio.quic.connection;

import io.netty.channel.Channel;
import io.netty.channel.ChannelPipeline;
import io.netty.util.AttributeKey;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.SocketAddress;

/**
 * Installs the Packet-aware adapters at Connection activation, after pre-connect
 * negotiation handed the per-connection context to this endpoint's port.
 */
public final class LsfPacketPipeline {
    private static final Logger LOGGER = LoggerFactory.getLogger("lsf_quic");
    public static final String INBOUND_HANDLER = "lsf_frame_in";
    public static final String OUTBOUND_HANDLER = "lsf_frame_out";
    private static final AttributeKey<LsfConnectionContext> CONTEXT_KEY =
            AttributeKey.valueOf("lsf_quic:connection_context");

    private LsfPacketPipeline() {
    }

    /** Called at TAIL of Connection.channelActive, before any Login packet can be processed. */
    public static void onChannelActive(Connection connection) {
        Channel channel = connection.channel();
        if (channel == null) {
            return;
        }
        SocketAddress remote = channel.remoteAddress();
        if (!(remote instanceof InetSocketAddress address) || address.getAddress() == null
                || !address.getAddress().isLoopbackAddress()) {
            // Hand-offs are keyed only by an ephemeral port; never let a non-loopback
            // connection claim one accidentally.
            return;
        }
        LsfConnectionContext context = connection.getDirection() == PacketFlow.CLIENTBOUND
                ? LsfConnectionContextRegistry.takeClientLoopback(address.getPort())
                : LsfConnectionContextRegistry.takeServerBackend(address.getPort());
        if (context == null) {
            return;
        }
        try {
            install(channel, context);
        } catch (RuntimeException e) {
            LOGGER.error("LSF QUIC: failed to install packet-aware pipeline for context {}", context.id(), e);
            context.close();
            channel.close();
        }
    }

    private static void install(Channel channel, LsfConnectionContext context) {
        if (!context.mode().isPacketAware()) {
            context.close();
            throw new IllegalStateException("Non-packet-aware context in hand-off registry: " + context.mode());
        }
        if (!context.isActive()) {
            throw new IllegalStateException("Packet-aware context is not active: state=" + context.state());
        }
        if (channel.attr(CONTEXT_KEY).get() != null) {
            context.close();
            throw new IllegalStateException("Channel already has an LSF QUIC context");
        }
        ChannelPipeline pipeline = channel.pipeline();
        if (pipeline.get("splitter") == null || pipeline.get("prepender") == null) {
            context.close();
            throw new IllegalStateException("Vanilla splitter/prepender not present when attaching LSF frames");
        }
        channel.attr(CONTEXT_KEY).set(context);
        pipeline.addBefore("splitter", INBOUND_HANDLER, new LsfFrameInboundHandler(context));
        pipeline.addBefore("prepender", OUTBOUND_HANDLER, new LsfFrameOutboundHandler(context));
        LOGGER.info("LSF QUIC packet-aware pipeline attached: context={} target={}:{} remote={} handlers={}",
                context.id(), context.targetHost(), context.targetPort(), channel.remoteAddress(), pipeline.names());
    }

    public static LsfConnectionContext context(Channel channel) {
        return channel == null ? null : channel.attr(CONTEXT_KEY).get();
    }

    public static boolean isPacketAware(Channel channel) {
        LsfConnectionContext context = context(channel);
        return context != null && context.isPacketAware() && !context.isClosed();
    }

    public static boolean isPacketAware(Connection connection) {
        return connection != null && isPacketAware(connection.channel());
    }
}
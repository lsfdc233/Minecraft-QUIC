package top.lsfstudio.quic.connection;

import io.netty.channel.Channel;
import io.netty.channel.ChannelPipeline;
import io.netty.util.AttributeKey;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundBundleDelimiterPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfPacketClassifier;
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
    /** Bit mask: 1 = serverbound custom payload logged, 2 = clientbound custom payload logged. */
    private static final AttributeKey<Integer> CUSTOM_PAYLOAD_SEEN =
            AttributeKey.valueOf("lsf_quic:custom_payload_seen");

    private LsfPacketPipeline() {
    }

    /**
     * Called at HEAD of PacketEncoder.encode. Only multi-stream connections have a hint.
     * The hint is consumed later by the outbound Frame adapter after the encoder/prepender.
     * A bundle (delimiter + every child + closing delimiter) is forced to S0 so the
     * vanilla bundler on the peer always sees it in order on one stream.
     */
    public static void onPacketEncoderHead(Channel channel, Packet<?> packet,
                                            ConnectionProtocol state, PacketFlow flow) {
        if (channel == null || packet == null) {
            return;
        }
        LsfConnectionContext context = context(channel);
        if (context == null || !context.isMultiStream() || context.isClosed()) {
            return;
        }
        boolean delimiter = packet instanceof ClientboundBundleDelimiterPacket;
        StreamType classified = null;
        LsfPacketClassifier.Direction lsfDirection = null;
        LsfPacketClassifier.ProtocolState lsfState = null;
        Class<?> coalescingClass = null;
        if (!delimiter) {
            try {
                lsfState = LsfPacketClassifier.ProtocolState.valueOf(state.name());
                lsfDirection = flow == PacketFlow.CLIENTBOUND
                        ? LsfPacketClassifier.Direction.CLIENTBOUND
                        : LsfPacketClassifier.Direction.SERVERBOUND;
                classified = LsfPacketClassifier.classify(lsfState, lsfDirection, packet.getClass());
                // Exact-class coalescing candidate: only ClientboundMoveEntityPacket.Rot in PLAY.
                // The handler re-checks the class/direction/state against the semantic registry
                // and builds slotKey from the encoded entityId + onGround (never class-name heuristics).
                if (flow == PacketFlow.CLIENTBOUND && state == ConnectionProtocol.PLAY
                        && packet.getClass() == ClientboundMoveEntityPacket.Rot.class) {
                    coalescingClass = packet.getClass();
                }
            } catch (RuntimeException e) {
                classified = StreamType.CONTROL;
                coalescingClass = null;
            }
        }
        if (packet.getClass().getName().endsWith("CustomPayloadPacket")) {
            int bit = flow == PacketFlow.CLIENTBOUND ? 2 : 1;
            Integer seen = channel.attr(CUSTOM_PAYLOAD_SEEN).get();
            if (seen == null || (seen & bit) == 0) {
                channel.attr(CUSTOM_PAYLOAD_SEEN).set((seen == null ? 0 : seen) | bit);
                LOGGER.info("LSF QUIC multi-stream: custom payload {} classified as {} (state={}, flow={})",
                        packet.getClass().getSimpleName(),
                        classified == null ? StreamType.CONTROL : classified,
                        state, flow);
            }
        }
        LsfOutboundRouting.recordSelection(channel, delimiter, classified);
        LsfOutboundRouting.recordCoalescingCandidate(channel, coalescingClass, lsfDirection, lsfState);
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
                ? LsfConnectionContextRegistry.takeClientLoopback(address)
                : LsfConnectionContextRegistry.takeServerBackend(address);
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
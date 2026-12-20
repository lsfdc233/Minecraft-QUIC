package top.lsfstudio.quic.connection;

import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfPacketClassifier.Direction;
import top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState;

import java.util.Objects;

/**
 * Pure per-channel hand-off between the PacketEncoder classification (Minecraft-aware
 * LsfPacketPipeline.onPacketEncoderHead) and the outbound Frame adapter. No Minecraft
 * imports so the bundle/selection state machine is unit-testable without the game classpath.
 */
public final class LsfOutboundRouting {
    private static final AttributeKey<StreamType> HINT =
            AttributeKey.valueOf("lsf_quic:outbound_stream_hint");
    private static final AttributeKey<Boolean> BUNDLE_OPEN =
            AttributeKey.valueOf("lsf_quic:bundle_open");
    private static final AttributeKey<CoalescingCandidate> COALESCING_CANDIDATE =
            AttributeKey.valueOf("lsf_quic:coalescing_candidate");

    /** Exact-class metadata captured at PacketEncoder HEAD for the packet being encoded. */
    public record CoalescingCandidate(Class<?> packetClass, Direction direction, ProtocolState state) {
        public CoalescingCandidate {
            Objects.requireNonNull(packetClass, "packetClass");
            Objects.requireNonNull(direction, "direction");
            Objects.requireNonNull(state, "state");
        }
    }

    private LsfOutboundRouting() {
    }

    /**
     * Records the outbound choice for the frame that PacketEncoder is about to encode.
     * A delimiter toggles bundle mode; both delimiters and all children in a bundle are
     * forced to S0 CONTROL so the peer's vanilla bundler sees one ordered stream.
     */
    public static void recordSelection(Channel channel, boolean bundleDelimiter, StreamType classifiedSelection) {
        Objects.requireNonNull(channel, "channel");
        boolean open = Boolean.TRUE.equals(channel.attr(BUNDLE_OPEN).get());
        StreamType selected;
        if (bundleDelimiter) {
            open = !open;
            channel.attr(BUNDLE_OPEN).set(open);
            selected = StreamType.CONTROL;
        } else if (open) {
            selected = StreamType.CONTROL;
        } else {
            selected = classifiedSelection == null ? StreamType.CONTROL : classifiedSelection;
        }
        channel.attr(HINT).set(selected);
    }

    /** Consumes and clears the hint for this encoded packet; default is conservative S0. */
    public static StreamType takeSelection(Channel channel) {
        Objects.requireNonNull(channel, "channel");
        StreamType selected = channel.attr(HINT).getAndSet(null);
        return selected == null ? StreamType.CONTROL : selected;
    }

    public static boolean isBundleOpen(Channel channel) {
        return Boolean.TRUE.equals(channel.attr(BUNDLE_OPEN).get());
    }

    /** Records (or clears) the exact-class coalescing candidate for the packet being encoded. */
    public static void recordCoalescingCandidate(Channel channel, Class<?> packetClass,
                                                Direction direction, ProtocolState state) {
        Objects.requireNonNull(channel, "channel");
        channel.attr(COALESCING_CANDIDATE).set(packetClass == null ? null
                : new CoalescingCandidate(packetClass, direction, state));
    }

    /** Consumes and clears the candidate for the encoded packet. */
    public static CoalescingCandidate takeCoalescingCandidate(Channel channel) {
        Objects.requireNonNull(channel, "channel");
        return channel.attr(COALESCING_CANDIDATE).getAndSet(null);
    }
}
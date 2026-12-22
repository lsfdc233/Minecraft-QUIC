package top.lsfstudio.quic.compat;

import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.ordering.LsfFrameRef;
import top.lsfstudio.quic.ordering.LsfSequenceTracker;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameFormatException;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.ProtocolVersion;
import top.lsfstudio.quic.protocol.v2.StreamInit;
import top.lsfstudio.quic.protocol.v2.StreamType;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Phase 6B: locks the numeric and string constants that make up the frozen 1.0 wire
 * contract. A deliberate protocol change must update this test together with
 * docs/protocol/lsf-quic-v2.md, docs/protocol/capability-negotiation.md and
 * CHANGELOG.md; accidental drift fails here.
 */
class ProtocolFreezeContractTest {

    @Test
    void frozenTransportTokensFrameVersionAndStreamInitVersion() {
        assertEquals("lsf-quic/1", QuicProtocol.ALPN);
        assertEquals("lsf-quic/2", QuicProtocol.ALPN_PACKET_V2);
        assertEquals("lsf-quic/3", QuicProtocol.ALPN_MULTI_STREAM_V2);
        assertEquals(1, QuicProtocol.STREAM_INIT_VERSION);

        assertEquals(2, ProtocolVersion.V2);
        assertEquals(2, ProtocolVersion.CURRENT);
        assertEquals(2, ProtocolVersion.MIN_SUPPORTED);
        assertEquals(2, ProtocolVersion.MAX_SUPPORTED);

        assertEquals(1, StreamInit.SUPPORTED_VERSION);
        assertEquals(25, StreamInit.PAYLOAD_SIZE);
        assertEquals(16, StreamInit.NONCE_SIZE);
        assertEquals("LSIN", new String(StreamInit.request(StreamType.CONTROL, new byte[16]).encode(), 0, 4,
                java.nio.charset.StandardCharsets.US_ASCII));
    }

    @Test
    void frozenFrameStreamAndStreamInitEnumIds() {
        assertEquals(List.of(1, 2, 3, 4, 5),
                Arrays.stream(FrameType.values()).map(FrameType::wireId).toList());
        assertEquals(1, FrameType.MINECRAFT_PACKET.wireId());
        assertEquals(2, FrameType.HANDSHAKE.wireId());
        assertEquals(3, FrameType.PING.wireId());
        assertEquals(4, FrameType.PONG.wireId());
        assertEquals(5, FrameType.GO_AWAY.wireId());

        assertEquals(List.of(0, 1, 2, 3, 4),
                Arrays.stream(StreamType.values()).map(StreamType::wireId).toList());
        assertEquals(List.of(0, 0, 1, 2, 3),
                Arrays.stream(StreamType.values()).map(StreamType::defaultPriority).toList());
        assertEquals(0, StreamType.CONTROL.wireId());
        assertEquals(1, StreamType.REALTIME.wireId());
        assertEquals(2, StreamType.INTERACTION.wireId());
        assertEquals(3, StreamType.ENTITY.wireId());
        assertEquals(4, StreamType.BULK.wireId());

        assertEquals(List.of(1, 2, 3),
                Arrays.stream(StreamInit.MessageType.values()).map(StreamInit.MessageType::wireId).toList());
        assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8),
                Arrays.stream(StreamInit.Status.values()).map(StreamInit.Status::wireId).toList());
        assertEquals(4, StreamInit.Status.ALREADY_BOUND.wireId());
        assertEquals(5, StreamInit.Status.TOO_MANY_STREAMS.wireId());
        assertEquals(6, StreamInit.Status.NONCE_MISMATCH.wireId());
        assertEquals(7, StreamInit.Status.INVALID_STATE.wireId());
        assertEquals(8, StreamInit.Status.INTERNAL_ERROR.wireId());
    }

    @Test
    void frozenFrameGeometryLimitsAndPacketTransportProfile() {
        assertEquals(0x4C53, FrameCodec.MAGIC);
        assertEquals(15, FrameCodec.FIXED_HEADER_SIZE);
        assertEquals(5, FrameCodec.MAX_VARINT_BYTES);
        assertEquals(25, FrameCodec.MAX_HEADER_BYTES);
        assertEquals(3, Frame.MAX_PRIORITY);
        assertEquals(0xFFFF_FFFFL, Frame.MAX_UINT32);
        assertEquals(0L, Frame.DEPENDENCY_NONE);
        assertEquals(1L, Frame.SEQUENCE_START);

        ProtocolLimits defaults = ProtocolLimits.DEFAULT;
        assertEquals(1_048_576, defaults.maxFrameSize());
        assertEquals(1_048_576, defaults.maxPacketSize());
        assertEquals(4_096, defaults.maxPendingFrames());
        assertEquals(16_777_216L, defaults.maxConnectionQueuedBytes());
        assertEquals(4_194_304L, defaults.maxStreamQueuedBytes());
        assertEquals(250L, defaults.maxDependencyWaitMs());

        ProtocolLimits packetTransport = ProtocolLimits.PACKET_TRANSPORT;
        assertEquals((1 << 21) - 1, ProtocolLimits.MAX_VARINT21_PACKET);
        assertEquals(2_097_151, packetTransport.maxPacketSize());
        assertEquals(2_097_176, packetTransport.maxFrameSize());
        assertEquals(defaults.maxPendingFrames(), packetTransport.maxPendingFrames());
        assertEquals(defaults.maxConnectionQueuedBytes(), packetTransport.maxConnectionQueuedBytes());
        assertEquals(defaults.maxStreamQueuedBytes(), packetTransport.maxStreamQueuedBytes());
        assertEquals(defaults.maxDependencyWaitMs(), packetTransport.maxDependencyWaitMs());
    }

    @Test
    void frozenDependencyPackingAndSequenceWrap() {
        assertEquals((1L << 29) - 1L, LsfFrameRef.MAX_DEPENDENCY_SEQUENCE);
        assertEquals(0x2000_0007L, LsfFrameRef.encodeDependency(StreamType.REALTIME, 7L));
        assertEquals(new LsfFrameRef(StreamType.REALTIME, 7L), LsfFrameRef.fromDependency(0x2000_0007L));
        assertEquals(0x8000_0001L, LsfFrameRef.encodeDependency(StreamType.BULK, 1L));
        assertEquals(new LsfFrameRef(StreamType.BULK, 1L), LsfFrameRef.fromDependency(0x8000_0001L));

        // 0 is "no dependency"; stream wire ids 5..7 and target sequence 0 are invalid.
        assertThrows(IllegalArgumentException.class, () -> LsfFrameRef.fromDependency(0L));
        assertThrows(IllegalArgumentException.class, () -> LsfFrameRef.fromDependency(0xA000_0001L));
        assertThrows(IllegalArgumentException.class, () -> LsfFrameRef.fromDependency(0xE000_0001L));
        assertThrows(IllegalArgumentException.class, () -> LsfFrameRef.fromDependency(0x2000_0000L));
        assertThrows(IllegalArgumentException.class, () -> new LsfFrameRef(StreamType.CONTROL, 1L << 29).dependencyId());
        assertThrows(IllegalArgumentException.class, () -> new LsfFrameRef(StreamType.CONTROL, 0L));

        LsfSequenceTracker tracker = new LsfSequenceTracker();
        tracker.setNext(StreamType.CONTROL, LsfSequenceTracker.Direction.OUTBOUND, Frame.MAX_UINT32);
        assertEquals(Frame.MAX_UINT32, tracker.reserveOutbound(StreamType.CONTROL));
        assertEquals(1L, tracker.reserveOutbound(StreamType.CONTROL),
                "sequence wrap must skip 0 (0xFFFFFFFF -> 1)");
        tracker.setNext(StreamType.CONTROL, LsfSequenceTracker.Direction.INBOUND, Frame.MAX_UINT32);
        assertEquals(LsfSequenceTracker.InboundResult.ACCEPTED,
                tracker.acceptInbound(StreamType.CONTROL, Frame.MAX_UINT32));
        assertEquals(1L, tracker.expectedInbound(StreamType.CONTROL));
        assertEquals(LsfSequenceTracker.InboundResult.INVALID_SEQUENCE,
                tracker.acceptInbound(StreamType.CONTROL, 0L));
    }

    @Test
    void frozenFrameErrorCodeNames() {
        assertEquals(List.of(
                        "BAD_MAGIC",
                        "UNSUPPORTED_VERSION",
                        "UNSUPPORTED_FRAME_TYPE",
                        "UNSUPPORTED_FLAGS",
                        "UNSUPPORTED_STREAM_TYPE",
                        "INVALID_PRIORITY",
                        "INVALID_SEQUENCE",
                        "INVALID_DEPENDENCY",
                        "INVALID_PACKET_ID",
                        "VARINT_MALFORMED",
                        "VARINT_OVERFLOW",
                        "FRAME_TOO_LARGE",
                        "PAYLOAD_TOO_LARGE",
                        "TRUNCATED_FRAME",
                        "TRAILING_DATA"),
                Arrays.stream(FrameFormatException.ErrorCode.values()).map(Enum::name).toList());
    }
}

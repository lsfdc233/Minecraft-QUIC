package top.lsfstudio.quic.connection;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import top.lsfstudio.quic.coalescing.LsfCoalescingPolicy;
import top.lsfstudio.quic.coalescing.LsfPacketSemanticRegistry;
import top.lsfstudio.quic.coalescing.LsfPacketSemantics;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.ProtocolLimits;
import top.lsfstudio.quic.protocol.v2.StreamInit;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfPacketClassifier.Direction;
import top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState;
import top.lsfstudio.quic.stream.LsfStreamManager;
import top.lsfstudio.quic.stream.LsfStreamRouter;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 3D deterministic acceptance on the real pre-sequence outbound handler: actual staged and
 * replaced counts, frame/byte savings of a same-turn same-slot Rot burst, the narrow one-turn
 * window (separate turns never merge), slot/intervening-operation isolation and the 32-frame
 * handler staging bound. Uses a dummy exact class + injected policy because the Minecraft Rot
 * class is not on the unit-test classpath; real-game staged/replaced frequency is NOT measured.
 */
class Phase3CoalescingAcceptanceTest {
    private static final byte[] NONCE = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};
    private static final ProtocolLimits LIMITS = ProtocolLimits.PACKET_TRANSPORT;
    private static final int ARBITRARY_ROT_PACKET_ID = 0x3F;

    /** Minimal exact-class stand-in for net.minecraft...ClientboundMoveEntityPacket.Rot. */
    private static final class RotationCandidate {
    }

    private static LsfCoalescingPolicy rotationPolicy() {
        LsfPacketSemanticRegistry registry = new LsfPacketSemanticRegistry();
        registry.register(RotationCandidate.class, Direction.CLIENTBOUND, ProtocolState.PLAY,
                LsfPacketSemantics.ENTITY_ROTATION_SNAPSHOT);
        return new LsfCoalescingPolicy(registry);
    }

    private static LsfConnectionContext multiContext() {
        LsfStreamManager manager = new LsfStreamManager(LsfStreamManager.Role.CLIENT, NONCE, LIMITS);
        for (StreamType type : StreamType.values()) {
            manager.beginClientStream(type);
            manager.acceptServerResponse(type, StreamInit.accept(type, NONCE).toFrame(1L));
        }
        LsfConnectionContext context = LsfConnectionContext.negotiatingMultiStream(
                "example.test", 25565, LIMITS, new LsfStreamRouter(manager), manager::close);
        context.markActive();
        return context;
    }

    private static byte[] bytes(ByteBuf buffer) {
        byte[] copy = new byte[buffer.readableBytes()];
        buffer.getBytes(buffer.readerIndex(), copy);
        return copy;
    }

    private static ByteBuf buf(byte[] data) {
        return Unpooled.wrappedBuffer(data);
    }

    private static byte[] rotEncoded(int entityId, int yRot, int xRot, boolean onGround) {
        ByteBuf packet = Unpooled.buffer();
        VarInts.write(packet, ARBITRARY_ROT_PACKET_ID);
        VarInts.write(packet, entityId);
        packet.writeByte(yRot);
        packet.writeByte(xRot);
        packet.writeByte(onGround ? 1 : 0);
        byte[] encoded = bytes(packet);
        packet.release();
        return encoded;
    }

    private static byte[] regularEncoded(int packetId, int... payload) {
        ByteBuf packet = Unpooled.buffer();
        VarInts.write(packet, packetId);
        for (int value : payload) {
            packet.writeByte(value);
        }
        byte[] encoded = bytes(packet);
        packet.release();
        return encoded;
    }

    private static byte[] vanillaFrame(byte[] encodedPacket) {
        ByteBuf framed = Unpooled.buffer();
        VarInts.write(framed, encodedPacket.length);
        framed.writeBytes(encodedPacket);
        byte[] result = bytes(framed);
        framed.release();
        return result;
    }

    private static void recordRotHint(EmbeddedChannel channel) {
        LsfOutboundRouting.recordSelection(channel, false, StreamType.ENTITY);
        LsfOutboundRouting.recordCoalescingCandidate(channel, RotationCandidate.class,
                Direction.CLIENTBOUND, ProtocolState.PLAY);
    }

    private static Frame readFrame(EmbeddedChannel channel) throws Exception {
        ByteBuf wire = channel.readOutbound();
        if (wire == null) {
            return null;
        }
        try {
            return FrameCodec.decode(bytes(wire), LIMITS);
        } finally {
            wire.release();
        }
    }

    private static ChannelPromise writeRot(LsfFrameOutboundHandler handler, EmbeddedChannel channel,
                                           List<ChannelPromise> promises, byte[] encoded) {
        recordRotHint(channel);
        ChannelPromise promise = channel.newPromise();
        channel.write(buf(vanillaFrame(encoded)), promise);
        promises.add(promise);
        return promise;
    }

    @Test
    void sixteenSameSlotRotSnapshotsInOneTurnStageReplaceOnceAndSaveMeasuredWireBytes() throws Exception {
        LsfConnectionContext context = multiContext();
        LsfFrameOutboundHandler handler = new LsfFrameOutboundHandler(context, rotationPolicy());
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            int snapshots = 16;
            List<ChannelPromise> promises = new ArrayList<>();
            byte[] latest = rotEncoded(42, 100, 77, false);
            for (int i = 0; i < snapshots; i++) {
                byte[] encoded = i == snapshots - 1 ? latest : rotEncoded(42, i, i + 1, false);
                ChannelPromise promise = writeRot(handler, channel, promises, encoded);
                if (i == 0) {
                    LsfFrameOutboundHandler.CoalescingCounters first = handler.coalescingCounters();
                    assertEquals(1, first.stagedOffers(), "first Rot is staged before sequence assignment");
                    assertEquals(0, first.replacedOffers());
                    assertEquals(0, first.emittedFrames());
                    assertFalse(promise.isDone(), "staged promise must not complete before the flush turn");
                    assertNull(channel.readOutbound(), "no frame emitted while all snapshots are staged");
                }
            }
            LsfFrameOutboundHandler.CoalescingCounters staged = handler.coalescingCounters();
            assertEquals(16, staged.stagedOffers(), "actual staged offer count");
            assertEquals(15, staged.replacedOffers(), "actual replaced-tail count: snapshots 2..16");
            assertEquals(0, staged.emittedFrames(), "nothing emitted before the next event-loop turn");
            assertNull(channel.readOutbound(), "all 16 snapshots still staged in one turn");
            for (ChannelPromise promise : promises) {
                assertFalse(promise.isDone(), "all aggregated promises wait for the one flushed frame");
            }

            channel.runPendingTasks(); // the one next-turn flush
            Frame merged = readFrame(channel);
            assertEquals(StreamType.ENTITY, merged.streamType());
            assertEquals(2L, merged.sequence(), "only ONE ENTITY sequence is allocated for 16 snapshots");
            assertArrayEquals(latest, merged.payload(), "the latest absolute rotation snapshot survives");
            assertNull(channel.readOutbound(), "no intermediate Rot frame is emitted");
            for (ChannelPromise promise : promises) {
                assertTrue(promise.isSuccess(), "every replaced/aggregated original promise must succeed");
            }
            LsfFrameOutboundHandler.CoalescingCounters flushed = handler.coalescingCounters();
            assertEquals(16, flushed.stagedOffers());
            assertEquals(15, flushed.replacedOffers());
            assertEquals(1, flushed.emittedFrames(), "16 staged snapshots became one emitted Frame");

            // Measured deterministic savings for this synthetic one-turn burst.
            long singleWireBytes = FrameCodec.encode(new Frame(FrameType.MINECRAFT_PACKET, 0,
                    StreamType.ENTITY, StreamType.ENTITY.defaultPriority(), 2L, 0L,
                    ARBITRARY_ROT_PACKET_ID, latest), LIMITS).length;
            assertEquals(22L, singleWireBytes, "one Rot Frame wire image: 15-byte header + 1-byte packetId + 1-byte payload length + 5-byte payload");
            long wireBefore = snapshots * singleWireBytes;
            long wireAfter = FrameCodec.encode(merged, LIMITS).length;
            assertEquals(352L, wireBefore, "16 uncoalesced Rot frames would be 16 x 22 wire bytes");
            assertEquals(22L, wireAfter);
            assertEquals(330L, wireBefore - wireAfter, "saved wire bytes in this burst = 15 x 22");
            assertEquals(5, latest.length, "one encoded Rot payload is packetId + entityId + yRot + xRot + onGround");
            assertEquals(75L, snapshots * (long) latest.length - merged.payload().length,
                    "payload bytes saved = 80 before vs 5 after");

            // The next ENTITY frame continues at sequence 3: no sequence gap after coalescing.
            byte[] next = regularEncoded(0x58, 1, 2, 3);
            LsfOutboundRouting.recordSelection(channel, false, StreamType.ENTITY);
            ChannelPromise p3 = channel.newPromise();
            channel.write(buf(vanillaFrame(next)), p3);
            channel.flush();
            assertTrue(p3.isSuccess());
            Frame following = readFrame(channel);
            assertEquals(3L, following.sequence(), "sequence continues at 3 directly after the merged seq 2");
            assertArrayEquals(next, following.payload());
            assertNull(channel.readOutbound());
            assertFalse(channel.finish());
        } finally {
            channel.finishAndReleaseAll();
            context.close();
        }
    }

    @Test
    void sameSlotSnapshotsInSeparateEventLoopTurnsAreNotCoalesced() throws Exception {
        LsfConnectionContext context = multiContext();
        LsfFrameOutboundHandler handler = new LsfFrameOutboundHandler(context, rotationPolicy());
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            List<ChannelPromise> promises = new ArrayList<>();
            byte[] first = rotEncoded(42, 10, 20, false);
            byte[] second = rotEncoded(42, 30, 40, false);
            writeRot(handler, channel, promises, first);
            channel.runPendingTasks(); // flush turn 1
            Frame firstFrame = readFrame(channel);
            assertEquals(2L, firstFrame.sequence());
            assertArrayEquals(first, firstFrame.payload());
            writeRot(handler, channel, promises, second);
            channel.runPendingTasks(); // flush turn 2
            Frame secondFrame = readFrame(channel);
            assertEquals(3L, secondFrame.sequence(), "separate turns never coalesce, even for the same slot");
            assertArrayEquals(second, secondFrame.payload());
            assertNull(channel.readOutbound());
            LsfFrameOutboundHandler.CoalescingCounters counters = handler.coalescingCounters();
            assertEquals(2, counters.stagedOffers());
            assertEquals(0, counters.replacedOffers(), "zero replacements when snapshots span two turns");
            assertEquals(2, counters.emittedFrames());
            assertTrue(promises.stream().allMatch(ChannelPromise::isSuccess));
            assertFalse(channel.finish());
        } finally {
            channel.finishAndReleaseAll();
            context.close();
        }
    }

    @Test
    void differentSlotsAndInterveningOperationAreNotReplacedAndCountersStayExact() throws Exception {
        LsfConnectionContext context = multiContext();
        LsfFrameOutboundHandler handler = new LsfFrameOutboundHandler(context, rotationPolicy());
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            List<ChannelPromise> promises = new ArrayList<>();
            byte[] e42old = rotEncoded(42, 1, 2, false);
            byte[] e42new = rotEncoded(42, 3, 4, false);
            byte[] e43 = rotEncoded(43, 5, 6, false);
            byte[] e42later = rotEncoded(42, 7, 8, false);
            writeRot(handler, channel, promises, e42old);
            writeRot(handler, channel, promises, e42new); // replaces e42old tail
            writeRot(handler, channel, promises, e43);     // different entity: appended, never replaces
            writeRot(handler, channel, promises, e42later); // tail is e43: appended, never merges across
            LsfFrameOutboundHandler.CoalescingCounters staged = handler.coalescingCounters();
            assertEquals(4, staged.stagedOffers());
            assertEquals(1, staged.replacedOffers(), "only the consecutive same-slot tail was replaced");
            assertEquals(0, staged.emittedFrames());

            // Intervening non-candidate ENTITY operation must flush pending first and stay in order.
            byte[] operation = regularEncoded(0x58, 9, 8, 7);
            LsfOutboundRouting.recordSelection(channel, false, StreamType.ENTITY);
            ChannelPromise opPromise = channel.newPromise();
            channel.write(buf(vanillaFrame(operation)), opPromise);
            channel.flush();
            assertTrue(opPromise.isSuccess());
            LsfFrameOutboundHandler.CoalescingCounters flushed = handler.coalescingCounters();
            assertEquals(4, flushed.stagedOffers());
            assertEquals(1, flushed.replacedOffers());
            assertEquals(3, flushed.emittedFrames(), "three staged Rot frames flushed before the operation");
            Frame frame2 = readFrame(channel);
            Frame frame3 = readFrame(channel);
            Frame frame4 = readFrame(channel);
            Frame frame5 = readFrame(channel);
            assertEquals(2L, frame2.sequence());
            assertEquals(3L, frame3.sequence());
            assertEquals(4L, frame4.sequence());
            assertEquals(5L, frame5.sequence());
            assertArrayEquals(e42new, frame2.payload(), "latest SAME-slot snapshot kept, not the replaced one");
            assertArrayEquals(e43, frame3.payload(), "different entity payload is untouched");
            assertArrayEquals(e42later, frame4.payload(), "later same-slot snapshot did not merge across entity 43");
            assertArrayEquals(operation, frame5.payload(), "intervening operation preserved at sequence 5");
            assertNull(channel.readOutbound());
            assertTrue(promises.stream().allMatch(ChannelPromise::isSuccess));
            assertTrue(opPromise.isSuccess());
            assertFalse(channel.finish());
        } finally {
            channel.finishAndReleaseAll();
            context.close();
        }
    }

    @Test
    void handlerStagingBoundOf32FlushesInsteadOfDroppingAndNeverGapsSequence() throws Exception {
        assertEquals(32, LsfFrameOutboundHandler.MAX_STAGED_FRAMES);
        LsfConnectionContext context = multiContext();
        LsfFrameOutboundHandler handler = new LsfFrameOutboundHandler(context, rotationPolicy());
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            List<ChannelPromise> promises = new ArrayList<>();
            List<byte[]> expectedPayloads = new ArrayList<>();
            for (int id = 0; id < 32; id++) {
                byte[] encoded = rotEncoded(1000 + id, id, id + 1, false);
                expectedPayloads.add(encoded);
                writeRot(handler, channel, promises, encoded);
            }
            LsfFrameOutboundHandler.CoalescingCounters full = handler.coalescingCounters();
            assertEquals(32, full.stagedOffers());
            assertEquals(0, full.replacedOffers(), "32 distinct entity ids never replace each other");
            assertEquals(0, full.emittedFrames());
            assertNull(channel.readOutbound());

            // 33rd distinct slot overflows the handler bound: stage() must flush the 32 staged frames
            // and then stage the incoming one (no drop, no promise failure, no unbounded staging).
            byte[] extra = rotEncoded(2000, 55, 66, true);
            expectedPayloads.add(extra);
            writeRot(handler, channel, promises, extra);
            LsfFrameOutboundHandler.CoalescingCounters afterOverflow = handler.coalescingCounters();
            assertEquals(33, afterOverflow.stagedOffers());
            assertEquals(0, afterOverflow.replacedOffers());
            assertEquals(32, afterOverflow.emittedFrames(), "bound overflow flushed the 32 older staged frames first");
            channel.runPendingTasks(); // flush the 33rd staged frame on its next turn
            channel.flush();
            LsfFrameOutboundHandler.CoalescingCounters finalCounters = handler.coalescingCounters();
            assertEquals(33, finalCounters.emittedFrames());
            for (int i = 0; i < 33; i++) {
                Frame frame = readFrame(channel);
                assertTrue(frame != null, "missing emitted frame " + i);
                assertEquals(2L + i, frame.sequence(), "contiguous sequence with no gap at bound flush");
                assertEquals(StreamType.ENTITY, frame.streamType());
                assertArrayEquals(expectedPayloads.get(i), frame.payload(), "payload order preserved at " + i);
            }
            assertNull(channel.readOutbound());
            for (ChannelPromise promise : promises) {
                assertTrue(promise.isSuccess(), "every promise completes after bounded staging flushes");
            }
            assertFalse(channel.finish());
        } finally {
            channel.finishAndReleaseAll();
            context.close();
        }
    }
}

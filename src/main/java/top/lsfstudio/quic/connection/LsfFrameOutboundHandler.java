package top.lsfstudio.quic.connection;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.lsfstudio.quic.coalescing.LsfCoalescingPolicy;
import top.lsfstudio.quic.coalescing.LsfCoalescingRuntime;
import top.lsfstudio.quic.coalescing.LsfPacketCoalescer;
import top.lsfstudio.quic.coalescing.LsfPacketDescriptor;
import top.lsfstudio.quic.coalescing.LsfPendingPacket;
import top.lsfstudio.quic.protocol.v2.Frame;
import top.lsfstudio.quic.protocol.v2.FrameCodec;
import top.lsfstudio.quic.protocol.v2.FrameFormatException;
import top.lsfstudio.quic.protocol.v2.FrameType;
import top.lsfstudio.quic.protocol.v2.StreamType;
import top.lsfstudio.quic.stream.LsfPacketClassifier.Direction;
import top.lsfstudio.quic.stream.LsfPacketClassifier.ProtocolState;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Outbound Frame v2 adapter, installed BEFORE {@code prepender} in the channel
 * pipeline (so it sees bytes AFTER prepender, per Netty's tail-to-head outbound
 * traversal). It replaces the vanilla length-prefixed wire packet with one LSF
 * MINECRAFT_PACKET frame.
 *
 * <p>Phase 3.7 pre-sequence coalescing staging lives here: an exact
 * ClientboundMoveEntityPacket.Rot candidate is offered to LsfPacketCoalescer with a
 * descriptor derived from the encoded entityId/rotation/onGround before any Frame
 * sequence is allocated. Consecutive same-entity/same-onGround Rot snapshots staged in
 * one event-loop turn replace only the unsent tail; sequences are allocated when the
 * staging buffer is drained. A non-coalescible packet drains staging first.</p>
 */
public final class LsfFrameOutboundHandler extends ChannelOutboundHandlerAdapter {
    private static final Logger LOGGER = LoggerFactory.getLogger("lsf_quic");
    /** At most this many staged packets; the handler also flushes on any other packet. */
    static final int MAX_STAGED_FRAMES = 32;

    private final LsfConnectionContext context;
    private final LsfPacketCoalescer<StagedWrite> coalescer;
    private boolean flushScheduled;
    private boolean closeListenerInstalled;
    private boolean loggedFirstStaged;
    private boolean loggedFirstCoalesced;
    // Package-private deterministic acceptance counters; only read from the handler's event loop.
    private long stagedOffers;
    private long replacedOffers;
    private long emittedFrames;

    /**
     * Package-private Phase 3 acceptance snapshot: staged offers accepted into pre-sequence staging,
     * offers that replaced an unsent same-slot tail, and frames actually emitted by staging flush.
     */
    record CoalescingCounters(long stagedOffers, long replacedOffers, long emittedFrames) {
    }

    CoalescingCounters coalescingCounters() {
        return new CoalescingCounters(stagedOffers, replacedOffers, emittedFrames);
    }

    public LsfFrameOutboundHandler(LsfConnectionContext context) {
        this(context, LsfCoalescingRuntime.newPolicy());
    }

    /** Package-private injection point for deterministic pure-Java coalescing tests. */
    LsfFrameOutboundHandler(LsfConnectionContext context, LsfCoalescingPolicy policy) {
        this.context = context;
        this.coalescer = new LsfPacketCoalescer<>(policy, MAX_STAGED_FRAMES);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (!(msg instanceof ByteBuf buf)) {
            ctx.write(msg, promise);
            return;
        }
        byte[] raw;
        try {
            raw = new byte[buf.readableBytes()];
            buf.readBytes(raw);
        } finally {
            ReferenceCountUtil.release(buf);
        }
        StreamType multiStreamSelection = context.isMultiStream()
                ? LsfOutboundRouting.takeSelection(ctx.channel())
                : null;
        LsfOutboundRouting.CoalescingCandidate candidate =
                LsfOutboundRouting.takeCoalescingCandidate(ctx.channel());
        try {
            ParsedPacket packet = parsePacket(raw);
            if (context.isMultiStream() && candidate != null && multiStreamSelection == StreamType.ENTITY) {
                LsfPacketDescriptor descriptor = descriptorFor(candidate, packet);
                if (descriptor != null) {
                    stage(ctx, descriptor, multiStreamSelection, packet, promise);
                    return;
                }
            }
            flushPending(ctx);
            writeFrame(ctx, packet, multiStreamSelection, promise);
        } catch (Throwable failure) {
            promise.tryFailure(failure);
        }
    }

    private LsfPacketDescriptor descriptorFor(LsfOutboundRouting.CoalescingCandidate candidate,
                                              ParsedPacket packet) {
        if (candidate.direction() != Direction.CLIENTBOUND || candidate.state() != ProtocolState.PLAY) {
            return null;
        }
        String slotKey;
        try {
            slotKey = rotationSlotKey(packet.encoded());
        } catch (RuntimeException invalidRotPayload) {
            return null; // never coalesce a packet whose exact Rot payload cannot be validated
        }
        if (slotKey == null) {
            return null;
        }
        LsfPacketDescriptor descriptor = new LsfPacketDescriptor(StreamType.ENTITY,
                candidate.packetClass(), candidate.direction(), candidate.state(), slotKey);
        return coalescer.policy().semanticsOf(descriptor).isPresent() ? descriptor : null;
    }

    /**
     * Rot payload after the packet-id VarInt is [entityId VarInt][yRot byte][xRot byte][onGround bool].
     * slotKey includes both entityId and onGround; a malformed/short payload is not coalescible.
     */
    private static String rotationSlotKey(byte[] encoded) {
        VarInts.Read packetId = VarInts.read(encoded, 0, encoded.length);
        VarInts.Read entityId = VarInts.read(encoded, packetId.nextOffset(), encoded.length);
        if (entityId.value() < 0) {
            return null;
        }
        int body = entityId.nextOffset();
        if (encoded.length - body != 3) {
            return null;
        }
        int onGround = encoded[body + 2] & 0xFF;
        if (onGround != 0 && onGround != 1) {
            return null;
        }
        return "entity:" + entityId.value() + ":ground:" + onGround;
    }

    private void stage(ChannelHandlerContext ctx, LsfPacketDescriptor descriptor, StreamType selection,
                       ParsedPacket packet, ChannelPromise promise) {
        ensureCloseListener(ctx);
        LsfPendingPacket<StagedWrite> oldTail = coalescer.peekTail(StreamType.ENTITY);
        StagedWrite staged = new StagedWrite(selection, packet, promise);
        LsfPacketCoalescer.OfferOutcome outcome;
        try {
            outcome = coalescer.offer(descriptor, staged, System.nanoTime());
        } catch (IllegalStateException capacityFull) {
            // Bound reached and the incoming packet cannot replace the same-slot tail: drain first,
            // then stage (sequence allocation still happens after coalescing in the drained prefix).
            flushPending(ctx);
            outcome = coalescer.offer(descriptor, staged, System.nanoTime());
        }
        stagedOffers++;
        if (outcome == LsfPacketCoalescer.OfferOutcome.REPLACED) {
            replacedOffers++;
        }
        if (outcome == LsfPacketCoalescer.OfferOutcome.REPLACED && oldTail != null) {
            staged.promises.addAll(oldTail.payload().promises);
        }
        if (!loggedFirstStaged) {
            loggedFirstStaged = true;
            LOGGER.info("LSF QUIC coalescing: staged first exact Rot snapshot slot={}", descriptor.slotKey());
        }
        if (outcome == LsfPacketCoalescer.OfferOutcome.REPLACED && !loggedFirstCoalesced) {
            loggedFirstCoalesced = true;
            LOGGER.info("LSF QUIC coalescing: replaced unsent Rot snapshot slot={} before sequence assignment", descriptor.slotKey());
        }
        if (!flushScheduled) {
            flushScheduled = true;
            try {
                ctx.executor().execute(() -> {
                    flushScheduled = false;
                    flushPending(ctx);
                });
            } catch (RuntimeException rejected) {
                flushScheduled = false;
                flushPending(ctx);
            }
        }
    }

    private void ensureCloseListener(ChannelHandlerContext ctx) {
        if (!closeListenerInstalled) {
            closeListenerInstalled = true;
            ctx.channel().closeFuture().addListener(future -> {
                if (!ctx.executor().inEventLoop()) {
                    ctx.executor().execute(() -> failAllPending(ctx));
                } else {
                    failAllPending(ctx);
                }
            });
        }
    }

    private void failAllPending(ChannelHandlerContext ctx) {
        for (StreamType type : StreamType.values()) {
            LsfPendingPacket<StagedWrite> pending;
            while ((pending = coalescer.poll(type)) != null) {
                pending.payload().fail(new IOException("channel closed before staged packet sequence could be assigned"));
            }
        }
    }

    /** Drains staged packets in order, allocating Frame sequences only now (pre-sequence staging). */
    private void flushPending(ChannelHandlerContext ctx) {
        if (coalescer.totalPending() == 0) {
            return;
        }
        if (!ctx.channel().isActive()) {
            failAllPending(ctx);
            return;
        }
        boolean wrote = false;
        for (StreamType type : StreamType.values()) {
            LsfPendingPacket<StagedWrite> pending;
            while ((pending = coalescer.poll(type)) != null) {
                StagedWrite staged = pending.payload();
                try {
                    Frame frame = context.streamRouter().newOutboundPacketFrame(
                            staged.selection, staged.packet.packetId(), staged.packet.encoded());
                    byte[] wire = FrameCodec.encode(frame, context.limits());
                    ByteBuf out = ctx.alloc().buffer(wire.length);
                    out.writeBytes(wire);
                    ChannelPromise aggregate = ctx.newPromise();
                    aggregate.addListener(future -> {
                        if (future.isSuccess()) {
                            staged.succeed();
                        } else {
                            staged.fail(future.cause());
                        }
                    });
                    ctx.write(out, aggregate);
                    emittedFrames++;
                    wrote = true;
                } catch (Throwable failure) {
                    staged.fail(failure);
                }
            }
        }
        if (wrote) {
            ctx.flush();
        }
    }

    private void writeFrame(ChannelHandlerContext ctx, ParsedPacket packet, StreamType selection,
                            ChannelPromise promise) throws FrameFormatException {
        Frame frame;
        if (context.isMultiStream()) {
            frame = context.streamRouter().newOutboundPacketFrame(selection, packet.packetId(), packet.encoded());
        } else {
            long sequence = context.allocateOutboundSequence();
            frame = new Frame(FrameType.MINECRAFT_PACKET, 0, StreamType.CONTROL, 0,
                    sequence, Frame.DEPENDENCY_NONE, packet.packetId(), packet.encoded());
        }
        byte[] wire = FrameCodec.encode(frame, context.limits());
        ByteBuf out = ctx.alloc().buffer(wire.length);
        out.writeBytes(wire);
        ctx.write(out, promise);
    }

    private record ParsedPacket(int packetId, byte[] encoded) {
    }

    private static final class StagedWrite {
        final StreamType selection;
        final ParsedPacket packet;
        final List<ChannelPromise> promises = new ArrayList<>();

        StagedWrite(StreamType selection, ParsedPacket packet, ChannelPromise promise) {
            this.selection = selection;
            this.packet = packet;
            this.promises.add(promise);
        }

        void succeed() {
            for (ChannelPromise promise : promises) {
                promise.trySuccess();
            }
        }

        void fail(Throwable failure) {
            for (ChannelPromise promise : promises) {
                promise.tryFailure(failure);
            }
        }
    }

    /**
     * Input is the prepender's output, exactly [VarInt length][encoded packet].
     * The encoded packet starts with the Minecraft packet-id VarInt; its remaining
     * bytes are the payload the vanilla decoder will read after splitter strips length.
     */
    static ParsedPacket parsePacket(byte[] raw) throws IOException {
        VarInts.Read length;
        try {
            length = VarInts.read(raw, 0, raw.length);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid packet length prefix: " + e.getMessage(), e);
        }
        int bodyLength = raw.length - length.nextOffset();
        if (length.value() < 0 || length.value() != bodyLength) {
            throw new IOException("Prepend length " + length.value() + " does not match the remaining " + bodyLength + " bytes");
        }
        byte[] encoded = Arrays.copyOfRange(raw, length.nextOffset(), raw.length);
        if (encoded.length == 0) {
            throw new IOException("Encoded packet has no packet-id VarInt");
        }
        VarInts.Read packetId;
        try {
            packetId = VarInts.read(encoded, 0, encoded.length);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid packet-id VarInt: " + e.getMessage(), e);
        }
        if (packetId.value() < 0) {
            throw new IOException("Packet-id VarInt does not fit a non-negative int: " + packetId.value());
        }
        return new ParsedPacket(packetId.value(), encoded);
    }
}
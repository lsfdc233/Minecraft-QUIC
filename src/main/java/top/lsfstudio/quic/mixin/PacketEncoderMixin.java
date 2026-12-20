package top.lsfstudio.quic.mixin;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.lsfstudio.quic.connection.LsfPacketPipeline;

/**
 * Phase 2D common-side hook: at HEAD of PacketEncoder.encode the exact ProtocolInfo
 * state/flow is known and the packet is still its real class (after vanilla bundle
 * unpacking and NeoForge packet filters). Only multi-stream channels are affected;
 * Phase 2C and all TCP/Phase 1 connections receive no hint.
 */
@Mixin(PacketEncoder.class)
public abstract class PacketEncoderMixin {
    @Inject(method = "encode", at = @At("HEAD"))
    private void lsfquic$classifyOutboundPacket(ChannelHandlerContext ctx, Packet<?> packet,
                                               ByteBuf out, CallbackInfo ci) {
        ProtocolInfo<?> info = ((PacketEncoder<?>) (Object) this).getProtocolInfo();
        LsfPacketPipeline.onPacketEncoderHead(ctx.channel(), packet, info.id(), info.flow());
    }
}

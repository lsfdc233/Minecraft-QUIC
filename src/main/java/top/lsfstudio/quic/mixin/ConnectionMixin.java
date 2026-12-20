package top.lsfstudio.quic.mixin;

import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import top.lsfstudio.quic.client.QuicClientBridge;

import java.net.InetSocketAddress;

/**
 * Replaces only the physical TCP destination for a pending user connection.
 * The caller keeps the original resolved address and passes the real host name
 * and port to {@code initiateServerboundPlayConnection}, so the Minecraft login
 * intention packet is unchanged.  Server-list pings never go through
 * ConnectScreen.startConnecting and therefore are not redirected.
 */
@Mixin(Connection.class)
public abstract class ConnectionMixin {
    @ModifyVariable(
            method = "connect(Ljava/net/InetSocketAddress;ZLnet/minecraft/network/Connection;)Lio/netty/channel/ChannelFuture;",
            at = @At("HEAD"),
            argsOnly = true
    )
    private static InetSocketAddress lsfquic$redirectClientEndpoint(InetSocketAddress original) {
        return QuicClientBridge.redirectResolvedAddress(original);
    }
}

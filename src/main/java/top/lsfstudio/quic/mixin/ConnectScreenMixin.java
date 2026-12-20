package top.lsfstudio.quic.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.TransferState;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.lsfstudio.quic.client.QuicClientBridge;

import javax.annotation.Nullable;

/**
 * Records the address the user actually asked for.  The endpoint rewrite happens
 * later in {@code Connection.connect}; keeping the logical address untouched means
 * the handshake still carries the real host/port and all vanilla ConnectScreen
 * side effects (re-entry guard, screen setup, transfer handling) remain intact.
 */
@Mixin(ConnectScreen.class)
public abstract class ConnectScreenMixin {
    @Inject(
            method = "startConnecting(Lnet/minecraft/client/gui/screens/Screen;Lnet/minecraft/client/Minecraft;Lnet/minecraft/client/multiplayer/resolver/ServerAddress;Lnet/minecraft/client/multiplayer/ServerData;ZLnet/minecraft/client/multiplayer/TransferState;)V",
            at = @At("HEAD")
    )
    private static void lsfquic$rememberRequestedAddress(
            Screen parent,
            Minecraft minecraft,
            ServerAddress address,
            ServerData serverData,
            boolean quickPlay,
            @Nullable TransferState transferState,
            CallbackInfo ci
    ) {
        // Same guard as vanilla: a second attempt while ConnectScreen is open is rejected.
        // Without this check the early return would leave a stale pending target behind.
        if (minecraft != null && minecraft.screen instanceof ConnectScreen) {
            return;
        }
        QuicClientBridge.rememberRequestedServer(address.getHost(), address.getPort());
    }
}
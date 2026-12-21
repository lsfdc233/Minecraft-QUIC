package top.lsfstudio.quic.mixin;

import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.Connection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import top.lsfstudio.quic.QuicConfig;
import top.lsfstudio.quic.connection.LsfAddressProjection;
import top.lsfstudio.quic.connection.LsfPacketPipeline;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import java.net.InetSocketAddress;
import java.net.SocketAddress;

/**
 * Phase 2C common-side hooks plus the Phase 5D optional server-side address projection.
 * They only act when the channel was pre-negotiated as packet-aware QUIC (/2 or /3);
 * every plain TCP and Phase 1 raw-tunnel connection is untouched.
 */
@Mixin(Connection.class)
public abstract class ConnectionIntegrationMixin {
    private static final Logger lsfquic$LOGGER = LoggerFactory.getLogger("lsf_quic");

    @Shadow
    private boolean encrypted;

    @Inject(
            method = "channelActive(Lio/netty/channel/ChannelHandlerContext;)V",
            at = @At("TAIL")
    )
    private void lsfquic$attachPacketAwareContext(ChannelHandlerContext ctx, CallbackInfo ci) {
        Connection connection = (Connection) (Object) this;
        LsfPacketPipeline.onChannelActive(connection);
        // Phase 5D: only after the one-shot handoff installed an active packet-aware context.
        if (lsfquic$projectRemoteAddressEnabled()) {
            LsfAddressProjection.project(connection);
        }
    }

    /**
     * Phase 5D optional projection: while an LSF packet-aware context is active, the
     * server-observed initial UDP endpoint wins over later writes to Connection.address
     * (for example Youer's proxy-forwarding fields). Plain TCP and connections without an
     * LSF context fall through to the original getter unchanged. require=0 keeps the mod
     * loadable if the vanilla getter signature changes; absence only disables this guard.
     */
    @Inject(
            method = "getRemoteAddress()Ljava/net/SocketAddress;",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void lsfquic$preferObservedRemoteAddress(CallbackInfoReturnable<SocketAddress> cir) {
        if (!lsfquic$projectRemoteAddressEnabled()) {
            return;
        }
        InetSocketAddress projected = LsfAddressProjection.observedRemoteAddress((Connection) (Object) this);
        if (projected != null) {
            cir.setReturnValue(projected);
        }
    }

    private static boolean lsfquic$projectRemoteAddressEnabled() {
        try {
            return QuicConfig.SERVER_PROJECT_REMOTE_ADDRESS.get();
        } catch (RuntimeException e) {
            // Config not loaded/available: fail closed to the pre-5D loopback behaviour.
            return false;
        }
    }

    @Inject(method = "setupCompression(IZ)V", at = @At("HEAD"), cancellable = true)
    private void lsfquic$skipCompressionForPacketAware(int threshold, boolean validate, CallbackInfo ci) {
        if (LsfPacketPipeline.isPacketAware((Connection) (Object) this)) {
            lsfquic$LOGGER.info("LSF QUIC packet-aware: skipped vanilla compression setup (threshold={}, validate={})", threshold, validate);
            ci.cancel();
        }
    }

    /** Normal NeoForge client (and ordinary NeoForge servers); absent on Youer. */
    @Inject(
            method = "setEncryptionKey(Ljavax/crypto/Cipher;Ljavax/crypto/Cipher;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void lsfquic$skipVanillaCipherForPacketAware(Cipher decryption, Cipher encryption, CallbackInfo ci) {
        if (skipCipherAndMarkEncrypted("setEncryptionKey")) {
            ci.cancel();
        }
    }

    /** Youer servers use a SecretKey/VelocityCipher setup method instead of setEncryptionKey. */
    @Inject(
            method = "setupEncryption(Ljavax/crypto/SecretKey;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void lsfquic$skipYouerCipherForPacketAware(SecretKey key, CallbackInfo ci) {
        if (skipCipherAndMarkEncrypted("setupEncryption")) {
            ci.cancel();
        }
    }

    private boolean skipCipherAndMarkEncrypted(String source) {
        if (!LsfPacketPipeline.isPacketAware((Connection) (Object) this)) {
            return false;
        }
        // Keep the online-mode API semantics (profile keys / secure chat / player list)
        // while QUIC TLS, not Minecraft's stream cipher, protects the bytes.
        this.encrypted = true;
        lsfquic$LOGGER.info("LSF QUIC packet-aware: skipped Minecraft stream cipher setup via {}; Connection.encrypted=true (QUIC TLS supplies encryption)", source);
        return true;
    }
}

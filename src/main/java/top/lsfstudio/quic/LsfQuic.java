package top.lsfstudio.quic;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.lsfstudio.quic.protocol.QuicProtocol;
import top.lsfstudio.quic.server.QuicServerService;

/**
 * LSF QUIC Transport - an optional, two-sided NeoForge mod for Minecraft 1.21.1.
 *
 * <p>Phase 1 deliberately contains no NeoForge payload channels. The transport is
 * negotiated only below Minecraft (QUIC/TLS ALPN + cert pin) and falls back to the
 * untouched vanilla TCP path. Therefore absent mods can never trigger required-channel
 * negotiation errors.</p>
 */
@Mod(LsfQuic.MOD_ID)
public final class LsfQuic {
    public static final String MOD_ID = "lsf_quic";
    public static final String PROTOCOL_ID = QuicProtocol.NAME;
    public static final String ALPN = QuicProtocol.ALPN;
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    public LsfQuic(IEventBus modEventBus, ModContainer modContainer) {
        modContainer.registerConfig(ModConfig.Type.COMMON, QuicConfig.SPEC);
        NeoForge.EVENT_BUS.addListener(QuicServerService::onServerStarting);
        NeoForge.EVENT_BUS.addListener(QuicServerService::onServerStopping);
        NeoForge.EVENT_BUS.addListener(QuicServerService::onServerStopped);
        LOGGER.info("LSF QUIC Transport loaded: {} (Phase 1: pinned single-stream QUIC with TCP fallback)", QuicProtocol.NAME);
    }
}
